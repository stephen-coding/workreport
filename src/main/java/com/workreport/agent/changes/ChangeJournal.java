package com.workreport.agent.changes;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.workreport.agent.changes.ChangeModel.*;

/** prepare 持久化后才允许文件适配器写入；重启核对从不重放写操作。 */
public final class ChangeJournal {
    public record FileVersion(byte[] bytes, String charset, String bom, Map<String, String> attributes) {
        public FileVersion { bytes = bytes == null ? null : bytes.clone(); attributes = Map.copyOf(attributes); }
        public FileVersion(byte[] bytes) { this(bytes, null, "", Map.of()); }
        @Override public byte[] bytes() { return bytes == null ? null : bytes.clone(); }
        FileState state() throws ChangeException { return snapshot(bytes, charset, bom, attributes); }
    }
    public record EditRequest(String invocationId, String fingerprint, String sessionId, String agentId,
                              String taskId, String toolCallId, String toolName, String path, String pathKey,
                              String action, String changeId, Long expectedRevision, String revertsOperationId) {
        public EditRequest(String invocationId, String fingerprint, String sessionId, String agentId,
                           String taskId, String toolCallId, String toolName, String path, String pathKey) {
            this(invocationId, fingerprint, sessionId, agentId, taskId, toolCallId, toolName, path, pathKey, "edit", null, null, null);
        }
    }
    public record Prepared(EditOperation operation, boolean replay) {}
    @FunctionalInterface public interface Reader { FileVersion read(String path) throws IOException; }
    private final ChangeStore store;
    public ChangeJournal(ChangeStore store) { this.store = store; }
    public ChangeStore store() { return store; }

    public synchronized Prepared prepare(EditRequest r, FileVersion before, FileVersion after) throws IOException {
        Manifest m = store.compact(System.currentTimeMillis());
        String action = r.action == null ? "edit" : r.action;
        if (!Set.of("edit", "undo", "revert", "keep").contains(action)) { throw new ChangeException("PROTOCOL_ERROR", "文件提交动作无效。"); }
        for (EditOperation existing : m.operations) {
            if (!existing.invocationId.equals(r.invocationId)) { continue; }
            ChangeSet owner = set(m, existing.changeSetId);
            if (!existing.fingerprint.equals(r.fingerprint) || !owner.sessionId.equals(r.sessionId)
                    || !existing.pathKey.equals(r.pathKey) || !existing.action.equals(action)) {
                throw new ChangeException("PROTOCOL_ERROR", "相同执行 ID 的参数不同。");
            }
            return new Prepared(existing, true);
        }
        if (m.operations.stream().anyMatch(op -> op.pathKey.equals(r.pathKey) && unsettled(op))) {
            throw new ChangeException("TOOL_RESULT_UNKNOWN", "此路径有待核对操作，不能再次自动写入。");
        }
        FileChange change = m.changes.stream().filter(c -> c.pathKey.equals(r.pathKey) && unresolved(c)).findFirst().orElse(null);
        if (change != null && !set(m, change.changeSetId).sessionId.equals(r.sessionId)) {
            throw new ChangeException("PENDING_CHANGE_OWNED_BY_OTHER_SESSION", "请先处理原会话的待确认变更。");
        }
        FileState beforeState = before.state(), afterState = after.state();
        if (change != null && (change.status.equals("conflict") || !sameContent(change.after, beforeState))) {
            if (!change.status.equals("conflict")) {
                change.status = "conflict"; change.conflictReason = "FILE_CHANGED";
                touch(m, change); store.save(m);
            }
            throw new ChangeException("FILE_CHANGED", "当前文件与 AI 后快照不同，请先处理冲突。");
        }
        if (!action.equals("edit")) {
            if (change == null || !change.id.equals(r.changeId) || r.expectedRevision == null || r.expectedRevision != change.revision) {
                throw new ChangeException("STALE_REVISION", "变更已更新或不属于当前会话。");
            }
            if (action.equals("undo") && !sameContent(afterState, change.before)) {
                throw new ChangeException("PROTOCOL_ERROR", "撤销目标不是原始快照。");
            }
            if (action.equals("keep") && !sameContent(beforeState, afterState)) {
                throw new ChangeException("PROTOCOL_ERROR", "保留操作不能修改文件。");
            }
            if (action.equals("revert")) {
                EditOperation previous = lastEdit(m, change.id);
                if (previous == null || !previous.invocationId.equals(r.revertsOperationId) || !sameContent(previous.before, afterState)) {
                    throw new ChangeException("NO_REVERTIBLE_OPERATION", "只能回退本会话最后一次尚未回退的编辑。");
                }
            }
        }
        long now = System.currentTimeMillis();
        if (change == null) {
            ChangeSet set = m.changeSets.stream().filter(s -> s.sessionId.equals(r.sessionId) && s.closedAt == null).findFirst().orElse(null);
            if (set == null) {
                set = new ChangeSet(); set.id = UUID.randomUUID().toString(); set.sessionId = r.sessionId;
                set.projectRootIdentity = m.projectRootIdentity; set.revision = m.revision;
                set.createdAt = now; set.updatedAt = now; m.changeSets.add(set);
            }
            change = new FileChange(); change.id = UUID.randomUUID().toString(); change.changeSetId = set.id;
            change.path = r.path; change.pathKey = r.pathKey; change.kind = kind(beforeState, afterState);
            change.before = beforeState; change.after = beforeState; change.status = "pending";
            change.lastTaskId = r.taskId; change.revision = m.revision; change.updatedAt = now;
            m.changes.add(change);
        }
        EditOperation op = new EditOperation();
        op.invocationId = r.invocationId; op.fingerprint = r.fingerprint; op.changeId = change.id; op.changeSetId = change.changeSetId;
        op.path = change.path; op.pathKey = change.pathKey; op.agentId = r.agentId; op.taskId = r.taskId;
        op.toolCallId = r.toolCallId; op.toolName = r.toolName; op.action = action; op.revertsOperationId = r.revertsOperationId;
        op.before = beforeState; op.after = afterState; op.preparedAt = now; op.status = "prepared";
        m.operations.add(op); change.operationIds.add(op.invocationId);
        if (!change.taskIds.contains(r.taskId)) { change.taskIds.add(r.taskId); }
        if (!change.agentIds.contains(r.agentId)) { change.agentIds.add(r.agentId); }
        touch(m, change);
        Map<String, byte[]> blobs = new LinkedHashMap<>();
        if (before.bytes != null) { blobs.put(beforeState.blobRef, before.bytes); }
        if (after.bytes != null) { blobs.put(afterState.blobRef, after.bytes); }
        store.save(m, blobs);
        return new Prepared(op, false);
    }

    /** 明确确认后的结束跟踪只提交账本，保留原始 AI 快照和冲突证据。 */
    public synchronized EditOperation acceptCurrent(EditRequest r, FileVersion observed) throws IOException {
        Manifest m = store.load();
        if (!"keep_current".equals(r.action) || !"user".equals(r.agentId)) { throw new ChangeException("PROTOCOL_ERROR", "仅允许用户结束跟踪。"); }
        EditOperation previous = m.operations.stream().filter(op -> op.invocationId.equals(r.invocationId)).findFirst().orElse(null);
        if (previous != null) {
            if (!previous.action.equals(r.action) || !previous.fingerprint.equals(r.fingerprint) || !previous.changeId.equals(r.changeId)
                    || !set(m, previous.changeSetId).sessionId.equals(r.sessionId)) { throw new ChangeException("PROTOCOL_ERROR", "相同执行 ID 的参数不同。"); }
            return previous;
        }
        FileChange change = m.changes.stream().filter(c -> c.id.equals(r.changeId) && c.pathKey.equals(r.pathKey) && unresolved(c)
                && set(m, c.changeSetId).sessionId.equals(r.sessionId)).findFirst().orElse(null);
        if (change == null || r.expectedRevision == null || change.revision != r.expectedRevision) {
            throw new ChangeException("STALE_REVISION", "目标文件已更新。");
        }
        if (m.operations.stream().anyMatch(op -> op.pathKey.equals(r.pathKey) && op.status.equals("prepared"))) {
            throw new ChangeException("TOOL_RESULT_UNKNOWN", "仍有尚未稳定的文件提交。");
        }
        FileState current = observed.state(); long now = System.currentTimeMillis();
        EditOperation op = new EditOperation();
        op.invocationId = r.invocationId; op.fingerprint = r.fingerprint; op.changeId = change.id; op.changeSetId = change.changeSetId;
        op.path = change.path; op.pathKey = change.pathKey; op.agentId = "user"; op.taskId = r.taskId;
        op.toolCallId = r.toolCallId; op.toolName = r.toolName; op.action = "keep_current";
        op.before = current; op.after = current; op.observed = current; op.preparedAt = now; op.committedAt = now; op.status = "applied";
        for (EditOperation old : m.operations) {
            if (old.changeId.equals(change.id) && old.status.equals("recovery_conflict") && old.resolvedBy == null) { old.resolvedBy = op.invocationId; }
        }
        m.operations.add(op); change.operationIds.add(op.invocationId);
        if (!change.taskIds.contains(r.taskId)) { change.taskIds.add(r.taskId); }
        if (!change.agentIds.contains("user")) { change.agentIds.add("user"); }
        change.status = "kept"; change.conflictReason = null; change.lastTaskId = r.taskId;
        touch(m, change); closeResolvedSet(m, change.changeSetId);
        store.save(m, observed.bytes == null ? Map.of() : Map.of(current.blobRef, observed.bytes));
        return op;
    }

    public synchronized EditOperation settle(String invocationId, FileVersion observed) throws IOException {
        return settle(invocationId, observed, null);
    }
    public synchronized EditOperation settle(String invocationId, FileVersion observed, String conflictReason) throws IOException {
        return settle(invocationId, observed, conflictReason, false);
    }
    public synchronized EditOperation settle(String invocationId, FileVersion observed, String conflictReason, boolean notApplied) throws IOException {
        Manifest m = store.load();
        EditOperation op = m.operations.stream().filter(item -> item.invocationId.equals(invocationId)).findFirst()
                .orElseThrow(() -> new ChangeException("UNKNOWN_INVOCATION", "找不到待核对操作。"));
        if (!op.status.equals("prepared")) { return op; }
        FileChange change = m.changes.stream().filter(c -> c.id.equals(op.changeId)).findFirst().orElseThrow();
        FileState actual = observed.state();
        if (conflictReason == null && sameContent(actual, op.after) && !(notApplied && sameContent(actual, op.before))) {
            op.status = "applied"; op.committedAt = Math.max(System.currentTimeMillis(), op.preparedAt);
            change.after = op.after; change.kind = kind(change.before, change.after);
            change.status = op.action.equals("keep") ? "kept" : op.action.equals("undo") ? "undone"
                    : sameContent(change.before, change.after) ? "net_zero" : "pending";
            change.conflictReason = null; change.lastTaskId = op.taskId;
        } else if (conflictReason == null && sameContent(actual, op.before)) {
            op.status = "aborted"; change.status = sameContent(change.before, change.after) ? "net_zero" : "pending";
        } else {
            op.status = "recovery_conflict"; op.observed = actual;
            change.after = op.after; change.kind = kind(change.before, change.after);
            change.status = "conflict"; change.conflictReason = conflictReason == null ? "RECOVERY_CONFLICT" : conflictReason;
        }
        touch(m, change); closeResolvedSet(m, change.changeSetId);
        Map<String, byte[]> blobs = new LinkedHashMap<>();
        if (op.observed != null && observed.bytes != null) { blobs.put(actual.blobRef, observed.bytes); }
        store.save(m, blobs);
        return op;
    }

    public synchronized List<EditOperation> recover(Reader read) throws IOException {
        Manifest m = store.load();
        List<EditOperation> result = new ArrayList<>();
        for (EditOperation op : m.operations) {
            if (op.status.equals("prepared")) { result.add(settle(op.invocationId, read.read(op.path))); }
        }
        return result;
    }
    public EditOperation lastEdit(Manifest m, String changeId) {
        List<EditOperation> stack = new ArrayList<>();
        for (EditOperation op : m.operations) {
            if (!op.changeId.equals(changeId) || !op.status.equals("applied")) { continue; }
            if (op.action.equals("edit")) { stack.add(op); }
            else if (op.action.equals("revert") && !stack.isEmpty() && Objects.equals(stack.getLast().invocationId, op.revertsOperationId)) { stack.removeLast(); }
        }
        return stack.isEmpty() ? null : stack.getLast();
    }
    private String kind(FileState before, FileState after) { return !before.exists ? "created" : !after.exists ? "deleted" : "modified"; }
    private ChangeSet set(Manifest m, String id) { return m.changeSets.stream().filter(s -> s.id.equals(id)).findFirst().orElseThrow(); }
    private void touch(Manifest m, FileChange change) {
        m.revision++; change.revision = m.revision; change.updatedAt = Math.max(System.currentTimeMillis(), change.updatedAt);
        ChangeSet set = set(m, change.changeSetId); set.revision = m.revision; set.updatedAt = Math.max(change.updatedAt, set.updatedAt);
    }
    private void closeResolvedSet(Manifest m, String id) {
        if (m.changes.stream().anyMatch(c -> c.changeSetId.equals(id) && unresolved(c))
                || m.operations.stream().anyMatch(op -> op.changeSetId.equals(id) && unsettled(op))) { return; }
        ChangeSet set = set(m, id); set.closedAt = Math.max(System.currentTimeMillis(), set.updatedAt);
    }
}
