package com.workreport.agent.changes;

import java.io.IOException;
import java.util.Objects;

import static com.workreport.agent.changes.ChangeJournal.*;
import static com.workreport.agent.changes.ChangeModel.*;

/** 项目队列内的准备、提交和核对流程；IDE 适配器不拥有快照。 */
public final class ChangeExecutor<T> {
    public record Captured<T>(SafeFiles.SafePath path, FileVersion version, T document) {}
    public record Restore(EditRequest request, FileVersion after) {}
    public interface Adapter<T> {
        T capture(SafeFiles.SafePath path) throws IOException;
        void check(SafeFiles.SafePath path, T ticket) throws IOException;
        void commit(Captured<T> file, FileVersion after, Runnable checkCancelled) throws IOException;
        void checkAfter(Captured<T> file, FileVersion after) throws IOException;
    }
    public interface Control {
        void check();
        void committed();
        default void prepared(EditOperation operation) {}
    }
    private final SafeFiles files;
    private final ChangeJournal journal;
    private final Adapter<T> adapter;
    private final ReadVersions versions = new ReadVersions();
    private boolean recovered;
    public ChangeExecutor(SafeFiles files, ChangeJournal journal, Adapter<T> adapter) {
        this.files = files; this.journal = journal; this.adapter = adapter;
    }
    public ChangeJournal journal() { return journal; }
    public ReadVersions versions() { return versions; }
    public synchronized void ready() throws IOException {
        if (!recovered) { journal.recover(path -> capture(path).version()); recovered = true; }
    }
    public Captured<T> capture(String raw) throws IOException {
        var path = files.resolve(raw); T ticket = adapter.capture(path);
        FileVersion version = files.read(path.path()); adapter.check(path, ticket);
        return new Captured<>(path, version, ticket);
    }
    public void remember(String taskId, String agentId, Captured<T> file) throws IOException {
        versions.remember(taskId, agentId, file.path.pathKey(), file.version.state());
    }
    public void checkRead(String taskId, String agentId, Captured<T> file, String expectedHash) throws IOException {
        versions.check(taskId, agentId, file.path.pathKey(), file.version.state(), expectedHash);
    }
    public EditOperation replay(String invocationId, String fingerprint, String sessionId) throws IOException {
        return replay(invocationId, fingerprint, sessionId, operation -> {});
    }
    public EditOperation replay(String invocationId, String fingerprint, String sessionId,
            java.util.function.Consumer<EditOperation> recorded) throws IOException {
        ready(); Manifest m = journal.store().load();
        EditOperation op = m.operations.stream().filter(o -> o.invocationId.equals(invocationId)).findFirst().orElse(null);
        if (op == null) { return null; }
        String owner = m.changeSets.stream().filter(s -> s.id.equals(op.changeSetId)).findFirst().orElseThrow().sessionId;
        if (!op.fingerprint.equals(fingerprint) || !owner.equals(sessionId)) {
            throw new ChangeException("PROTOCOL_ERROR", "相同执行 ID 的参数或会话不同。");
        }
        recorded.accept(op);
        return completed(op);
    }
    private EditOperation completed(EditOperation op) throws IOException {
        if (op.status.equals("applied")) { return op; }
        throw new ChangeException(op.status.equals("aborted") ? "OPERATION_ABORTED" : "TOOL_RESULT_UNKNOWN",
                "该调用已记录为未应用或待核对，不会自动重试写入。");
    }
    public void verify(Captured<T> file, Runnable checkCancelled) throws IOException {
        checkCancelled.run(); adapter.check(file.path, file.document);
        FileVersion current = files.read(file.path.path());
        if (!sameContent(current.state(), file.version.state()) || !current.attributes().equals(file.version.attributes())) {
            throw new ChangeException("FILE_CHANGED", "文件或属性在确认期间发生变化，请重新读取。");
        }
        adapter.check(file.path, file.document); checkCancelled.run();
    }
    public EditOperation apply(EditRequest request, Captured<T> file, FileVersion after, Control control) throws IOException {
        ready(); verify(file, control::check);
        Prepared prepared = journal.prepare(request, file.version, after);
        control.prepared(prepared.operation());
        if (prepared.replay()) { return completed(prepared.operation()); }
        Exception failure = null; boolean submitted = false; String conflict = null;
        try {
            verify(file, control::check);
            if (!"keep".equals(request.action())) { adapter.commit(file, after, control::check); }
            submitted = true; control.committed();
            try { adapter.checkAfter(file, after); }
            catch (IOException | RuntimeException error) { failure = error; conflict = "DOCUMENT_CHANGED"; }
        } catch (IOException | RuntimeException error) { failure = error; }
        EditOperation op;
        try {
            FileVersion observed = files.read(file.path.path());
            if (!sameContent(observed.state(), file.version.state())) { control.committed(); }
            op = journal.settle(request.invocationId(), observed, conflict, !submitted);
        } catch (IOException | RuntimeException error) {
            throw new ChangeException("TOOL_RESULT_UNKNOWN", "提交后核对或持久化失败，保留日志等待恢复：" + error.getMessage());
        }
        if (op.status.equals("applied") && failure == null && submitted) {
            versions.remember(request.taskId(), request.agentId(), file.path.pathKey(), op.after); return op;
        }
        if (failure instanceof IOException io) { throw io; }
        if (failure instanceof RuntimeException runtime) { throw runtime; }
        throw new ChangeException(op.status.equals("recovery_conflict") ? "FILE_CHANGED" : "WRITE_NOT_APPLIED", "实际文件与目标不一致，请查看变更记录。");
    }
    public Restore restoreRequest(EditRequest base, String action, String changeId, Long revision) throws IOException {
        if (!java.util.Set.of("revert", "undo", "keep").contains(action)) { throw new ChangeException("PROTOCOL_ERROR", "恢复动作无效。"); }
        ready(); Manifest m = journal.store().load();
        FileChange change = m.changes.stream().filter(c -> c.pathKey.equals(base.pathKey()) && unresolved(c)
                && m.changeSets.stream().anyMatch(s -> s.id.equals(c.changeSetId) && s.sessionId.equals(base.sessionId())))
                .findFirst().orElse(null);
        if (change == null || (changeId != null && !Objects.equals(changeId, change.id)) || (revision != null && revision != change.revision)) {
            throw new ChangeException("STALE_REVISION", "没有属于当前会话的待处理变更，或变更版本已经更新。");
        }
        EditOperation previous = action.equals("revert") ? journal.lastEdit(m, change.id) : null;
        if (action.equals("revert") && previous == null) { throw new ChangeException("NO_REVERTIBLE_OPERATION", "没有可回退的编辑。"); }
        FileState target = action.equals("keep") ? change.after : previous != null ? previous.before : change.before;
        EditRequest request = new EditRequest(base.invocationId(), base.fingerprint(), base.sessionId(), base.agentId(), base.taskId(),
                base.toolCallId(), base.toolName(), base.path(), base.pathKey(), action, change.id, change.revision,
                previous == null ? null : previous.invocationId);
        return new Restore(request, new FileVersion(journal.store().bytes(target), target.charset, target.bom, target.attributes));
    }
}
