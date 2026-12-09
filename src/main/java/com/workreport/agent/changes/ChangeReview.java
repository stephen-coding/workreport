package com.workreport.agent.changes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import static com.workreport.agent.changes.ChangeModel.*;

/** 仅供本地用户审阅，使用项目文件队列；不接受任意文件路径或内容。 */
public final class ChangeReview<T> {
    public record Request(String actionId, String sessionId, String changeSetId, long revision, String action, String changeId) {}
    public record Result(String actionId, long succeeded, long conflicts, long failed, List<ReviewItem> items) {}
    @FunctionalInterface public interface Queue { <R> CompletableFuture<R> enqueue(Callable<R> work); }
    @FunctionalInterface public interface Confirmation { boolean approve(String path) throws IOException; }
    private static final Set<String> CONFLICTS = Set.of("FILE_CHANGED", "DIRTY_DOCUMENT", "DOCUMENT_CHANGED", "TOOL_RESULT_UNKNOWN", "STALE_REVISION");
    private final ChangeExecutor<T> executor;
    private final Queue queue;
    private final Predicate<String> busy;
    private final Confirmation confirmCurrent;
    public ChangeReview(ChangeExecutor<T> executor, Queue queue, Predicate<String> busy) {
        this(executor, queue, busy, path -> false);
    }
    public ChangeReview(ChangeExecutor<T> executor, Queue queue, Predicate<String> busy, Confirmation confirmCurrent) {
        this.executor = executor; this.queue = queue; this.busy = busy; this.confirmCurrent = confirmCurrent;
    }
    // A row action must name its target: a null changeId widens the action to every unresolved
    // file in the set, so only the explicit "keep all / undo all" buttons may omit it.
    // 行级动作必须点名目标：changeId 为 null 会放大成集合内全部未决文件，
    // 只有明确的「全部保留/全部撤销」按钮才可以省略。
    public static Request rowAction(String actionId, String sessionId, ChangeSummary.SetRow set,
                                    String action, ChangeSummary.FileRow file) {
        if (file == null || file.id() == null || file.id().isEmpty()) {
            throw new IllegalArgumentException("行级变更动作缺少目标文件。");
        }
        return new Request(actionId, sessionId, set.id(), set.revision(), action, file.id());
    }

    public static Request setAction(String actionId, String sessionId, ChangeSummary.SetRow set, String action) {
        return new Request(actionId, sessionId, set.id(), set.revision(), action, null);
    }

    public CompletableFuture<Result> apply(Request request) { return queue.enqueue(() -> run(request)); }
    /** 在项目队列内核对中断的审阅动作；结果持久化后才能进入过期清理。 */
    public CompletableFuture<List<Result>> recover() { return queue.enqueue(() -> reconcileInterrupted(executor)); }
    /** 调用方已持有项目队列时直接调用，不再排队等待自身。未开始的目标不自动续写。 */
    public static List<Result> reconcileInterrupted(ChangeExecutor<?> executor) throws IOException {
        executor.ready();
        if (executor.journal().store().load().reviewActions.stream().allMatch(a -> a.completedAt != null)) { return List.of(); }
        executor.journal().recover(path -> executor.capture(path).version());
        Manifest m = executor.journal().store().load();
        List<Result> results = new ArrayList<>();
        for (ReviewAction action : m.reviewActions) {
            if (action.completedAt != null) { continue; }
            settle(m, action); results.add(result(action));
        }
        m.revision++; executor.journal().store().save(m); return List.copyOf(results);
    }
    // 只依据已持久化的操作判断结果；没有操作记录的目标视为未开始，不自动续写。
    private static void settle(Manifest m, ReviewAction action) {
        for (ReviewItem item : action.items) {
            if (!item.state.equals("waiting")) { continue; }
            EditOperation op = m.operations.stream().filter(o -> o.invocationId.equals(item.invocationId)).findFirst().orElse(null);
            item.state = op != null && op.status.equals("applied") ? "succeeded"
                    : op != null && op.status.equals("recovery_conflict") ? "conflict" : "failed";
            item.errorCode = item.state.equals("succeeded") ? null : item.state.equals("conflict") ? "TOOL_RESULT_UNKNOWN" : "ACTION_INTERRUPTED";
        }
        action.completedAt = Math.max(System.currentTimeMillis(), action.createdAt);
    }
    private void stable(String sessionId) throws ChangeException {
        if (busy.test(sessionId)) { throw new ChangeException("SESSION_BUSY", "任务仍在执行或等待取消确认。"); }
    }
    private static final class Busy extends IllegalStateException {}
    private Result run(Request r) throws IOException {
        if (r == null || !validId(r.actionId) || !validId(r.sessionId) || !validId(r.changeSetId) || r.revision < 0
                || r.revision > 9007199254740991L || r.action == null || !Set.of("keep", "undo", "keep_current").contains(r.action)
                || (r.action.equals("keep_current") && r.changeId == null)
                || (r.changeId != null && r.changeId.isEmpty())) { throw new ChangeException("INVALID_ARGUMENT", "变更操作参数无效。"); }
        stable(r.sessionId); executor.ready();
        String fingerprint = digest(List.of(r.sessionId, r.changeSetId, String.valueOf(r.revision), r.action, r.changeId == null ? "" : r.changeId));
        Manifest m = executor.journal().store().load();
        ReviewAction previous = m.reviewActions.stream().filter(a -> a.actionId.equals(r.actionId)).findFirst().orElse(null);
        if (previous != null) {
            if (!previous.fingerprint.equals(fingerprint)) { throw new ChangeException("PROTOCOL_ERROR", "相同 actionId 的参数不同。"); }
            if (previous.completedAt != null) { return result(previous); }
            // 中断后的重复请求只核对已有提交，未开始的项目不会自动续写。
            executor.journal().recover(path -> executor.capture(path).version());
            m = executor.journal().store().load();
            ReviewAction action = action(m, r.actionId);
            settle(m, action); save(m); return result(action);
        }
        ChangeSet set = m.changeSets.stream().filter(s -> s.id.equals(r.changeSetId) && s.sessionId.equals(r.sessionId) && s.closedAt == null).findFirst().orElse(null);
        if (set == null || set.revision != r.revision) { throw new ChangeException("STALE_REVISION", "会话变更集合已经更新，请刷新。"); }
        List<FileChange> targets = m.changes.stream().filter(c -> c.changeSetId.equals(set.id) && unresolved(c)
                && (r.changeId == null || c.id.equals(r.changeId))).toList();
        if (targets.isEmpty()) { throw new ChangeException("STALE_REVISION", "没有属于当前会话的待处理文件。"); }
        if (m.operations.stream().anyMatch(op -> op.changeSetId.equals(set.id) && op.status.equals("prepared"))) {
            throw new ChangeException("TOOL_RESULT_UNKNOWN", "仍有尚未稳定的文件提交。");
        }
        ReviewAction action = new ReviewAction();
        action.actionId = r.actionId; action.fingerprint = fingerprint; action.sessionId = r.sessionId;
        action.changeSetId = set.id; action.revision = set.revision; action.action = r.action; action.changeId = r.changeId;
        action.createdAt = System.currentTimeMillis();
        for (FileChange change : targets) {
            ReviewItem item = new ReviewItem(); item.changeId = change.id; item.revision = change.revision;
            item.invocationId = "review:" + digest(List.of(r.actionId, change.id)); item.state = "waiting";
            action.items.add(item);
        }
        m.reviewActions.add(action); save(m);
        for (ReviewItem target : action.items) {
            stable(r.sessionId);
            String state = "succeeded", errorCode = null;
            try {
                Manifest current = executor.journal().store().load();
                FileChange change = current.changes.stream().filter(c -> c.id.equals(target.changeId)).findFirst().orElseThrow();
                if (change.revision != target.revision || !unresolved(change)) { throw new ChangeException("STALE_REVISION", "目标文件已更新。"); }
                var base = new ChangeJournal.EditRequest(target.invocationId, fingerprint, r.sessionId,
                        "user", "review:" + r.actionId, "", "user_" + r.action, change.path, change.pathKey, r.action, change.id, target.revision, null);
                var control = new ChangeExecutor.Control() {
                    public void check() { if (busy.test(r.sessionId)) { throw new Busy(); } }
                    public void committed() {}
                };
                if (r.action.equals("keep_current")) {
                    var file = executor.capture(change.path);
                    if (!confirmCurrent.approve(change.path)) { throw new ChangeException("PERMISSION_DENIED", "未确认结束跟踪。"); }
                    executor.verify(file, control::check);
                    executor.journal().acceptCurrent(base, file.version());
                } else {
                    if (change.status.equals("conflict")) { throw new ChangeException("FILE_CHANGED", "请先处理文件冲突。"); }
                    var restore = executor.restoreRequest(base, r.action, change.id, target.revision);
                    executor.apply(restore.request(), executor.capture(change.path), restore.after(), control);
                }
            } catch (IOException | RuntimeException error) {
                errorCode = error instanceof ChangeException ce ? ce.code : error instanceof Busy ? "SESSION_BUSY" : "FILE_IO_ERROR";
                state = CONFLICTS.contains(errorCode) ? "conflict" : "failed";
            }
            m = executor.journal().store().load();
            ReviewItem item = action(m, r.actionId).items.stream().filter(i -> i.changeId.equals(target.changeId)).findFirst().orElseThrow();
            item.state = state; item.errorCode = errorCode; save(m);
        }
        m = executor.journal().store().load();
        ReviewAction completed = action(m, r.actionId);
        completed.completedAt = Math.max(System.currentTimeMillis(), completed.createdAt); save(m); return result(completed);
    }
    private ReviewAction action(Manifest m, String id) { return m.reviewActions.stream().filter(a -> a.actionId.equals(id)).findFirst().orElseThrow(); }
    private void save(Manifest m) throws IOException { m.revision++; executor.journal().store().save(m); }
    private static Result result(ReviewAction action) {
        List<ReviewItem> items = JSON.fromJson(JSON.toJson(action), ReviewAction.class).items;
        return new Result(action.actionId, items.stream().filter(i -> i.state.equals("succeeded")).count(),
                items.stream().filter(i -> i.state.equals("conflict")).count(), items.stream().filter(i -> i.state.equals("failed")).count(), List.copyOf(items));
    }
    private String digest(List<String> values) { return hash(JSON.toJson(values).getBytes(StandardCharsets.UTF_8)); }
    private boolean validId(String value) { return value != null && !value.isEmpty() && value.length() <= 256; }
}
