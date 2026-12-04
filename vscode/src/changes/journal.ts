import { randomUUID } from "crypto";
import { ChangeStore } from "./store";
import { ChangeError, copy, EditOperation, FileChange, FileState, Manifest, sameContent, snapshot, unresolved, unsettled } from "./model";

export interface FileVersion {
  bytes: Buffer | null;
  charset?: string | null;
  bom?: string;
  attributes?: Record<string, string>;
}
export interface EditRequest {
  invocationId: string;
  fingerprint: string;
  sessionId: string;
  agentId: string;
  taskId: string;
  toolCallId: string;
  toolName: string;
  path: string;
  pathKey: string;
  action?: EditOperation["action"];
  changeId?: string;
  expectedRevision?: number;
  revertsOperationId?: string;
}
export interface Prepared { operation: EditOperation; replay: boolean }
const stateOf = (v: FileVersion): FileState => snapshot(v.bytes, v.charset ?? null, v.bom ?? "", v.attributes ?? {});
const frozenVersion = (v: FileVersion): FileVersion => ({ ...v, bytes: v.bytes === null ? null : Buffer.from(v.bytes), attributes: { ...v.attributes } });

// 日志状态机与文件适配分离：prepare 成功后才允许写入；settle 只根据实际字节核对。
export class ChangeJournal {
  private tail: Promise<unknown> = Promise.resolve();
  constructor(readonly store: ChangeStore) {}
  private serial<T>(work: () => Promise<T>): Promise<T> {
    const next = this.tail.then(work); this.tail = next.catch(() => undefined); return next;
  }

  prepare(request: EditRequest, before: FileVersion, after: FileVersion): Promise<Prepared> {
    const r = copy(request), first = frozenVersion(before), last = frozenVersion(after);
    return this.serial(() => this.prepareNow(r, first, last));
  }

  private async prepareNow(r: EditRequest, before: FileVersion, after: FileVersion): Promise<Prepared> {
    const m = await this.store.compact();
    const action = r.action ?? "edit";
    if (!["edit", "undo", "revert", "keep"].includes(action)) { throw new ChangeError("PROTOCOL_ERROR", "文件提交动作无效。"); }
    const existing = m.operations.find(op => op.invocationId === r.invocationId);
    if (existing) {
      const owner = m.changeSets.find(set => set.id === existing.changeSetId)!;
      if (existing.fingerprint !== r.fingerprint || owner.sessionId !== r.sessionId || existing.pathKey !== r.pathKey || existing.action !== action) {
        throw new ChangeError("PROTOCOL_ERROR", "相同执行 ID 的参数不同。");
      }
      return { operation: copy(existing), replay: true };
    }
    if (m.operations.some(op => op.pathKey === r.pathKey && unsettled(op))) {
      throw new ChangeError("TOOL_RESULT_UNKNOWN", "此路径有待核对操作，不能再次自动写入。");
    }
    let change = m.changes.find(c => c.pathKey === r.pathKey && unresolved(c));
    if (change && m.changeSets.find(s => s.id === change!.changeSetId)!.sessionId !== r.sessionId) {
      throw new ChangeError("PENDING_CHANGE_OWNED_BY_OTHER_SESSION", "请先处理原会话的待确认变更。");
    }
    const beforeState = stateOf(before), afterState = stateOf(after);
    if (change && (change.status === "conflict" || !sameContent(change.after, beforeState))) {
      if (change.status !== "conflict") {
        change.status = "conflict"; change.conflictReason = "FILE_CHANGED";
        this.touch(m, change); await this.store.save(m);
      }
      throw new ChangeError("FILE_CHANGED", "当前文件与 AI 后快照不同，请先处理冲突。");
    }
    if (action !== "edit") {
      if (!change || r.changeId !== change.id || r.expectedRevision !== change.revision) {
        throw new ChangeError("STALE_REVISION", "变更已更新或不属于当前会话。");
      }
      if (action === "undo" && !sameContent(afterState, change.before)) {
        throw new ChangeError("PROTOCOL_ERROR", "撤销目标不是原始快照。");
      }
      if (action === "keep" && !sameContent(beforeState, afterState)) {
        throw new ChangeError("PROTOCOL_ERROR", "保留操作不能修改文件。");
      }
      if (action === "revert") {
        const previous = this.lastEdit(m, change.id);
        if (!previous || previous.invocationId !== r.revertsOperationId || !sameContent(previous.before, afterState)) {
          throw new ChangeError("NO_REVERTIBLE_OPERATION", "只能回退本会话最后一次尚未回退的编辑。");
        }
      }
    }
    const now = Date.now();
    if (!change) {
      let set = m.changeSets.find(s => s.sessionId === r.sessionId && s.closedAt === null);
      if (!set) {
        set = { schemaVersion: 1, id: randomUUID(), sessionId: r.sessionId, projectRootIdentity: m.projectRootIdentity,
          revision: m.revision, createdAt: now, updatedAt: now, closedAt: null };
        m.changeSets.push(set);
      }
      change = { id: randomUUID(), changeSetId: set.id, path: r.path, pathKey: r.pathKey,
        kind: this.kind(beforeState, afterState), before: beforeState, after: beforeState, status: "pending",
        operationIds: [], taskIds: [], agentIds: [], lastTaskId: r.taskId, conflictReason: null,
        addedLines: null, deletedLines: null, revision: m.revision, updatedAt: now };
      m.changes.push(change);
    }
    const op: EditOperation = { invocationId: r.invocationId, fingerprint: r.fingerprint, changeId: change.id,
      changeSetId: change.changeSetId, path: change.path, pathKey: change.pathKey,
      agentId: r.agentId, toolCallId: r.toolCallId, toolName: r.toolName, taskId: r.taskId, action,
      revertsOperationId: r.revertsOperationId ?? null, before: beforeState, after: afterState, observed: null,
      preparedAt: now, committedAt: null, status: "prepared" };
    m.operations.push(op);
    change.operationIds.push(op.invocationId);
    if (!change.taskIds.includes(r.taskId)) { change.taskIds.push(r.taskId); }
    if (!change.agentIds.includes(r.agentId)) { change.agentIds.push(r.agentId); }
    this.touch(m, change);
    const blobs = new Map<string, Buffer>();
    if (before.bytes !== null) { blobs.set(beforeState.blobRef!, before.bytes); }
    if (after.bytes !== null) { blobs.set(afterState.blobRef!, after.bytes); }
    await this.store.save(m, blobs);
    return { operation: copy(op), replay: false };
  }

  // 明确确认后的结束跟踪仅提交账本；保留原始 AI 快照及冲突证据，不写项目文件。
  acceptCurrent(request: EditRequest, observed: FileVersion): Promise<EditOperation> {
    const r = copy(request), frozen = frozenVersion(observed);
    return this.serial(async () => {
      const m = await this.store.load();
      if (r.action !== "keep_current" || r.agentId !== "user") { throw new ChangeError("PROTOCOL_ERROR", "仅允许用户结束跟踪。"); }
      const previous = m.operations.find(op => op.invocationId === r.invocationId);
      if (previous) {
        if (previous.action !== r.action || previous.fingerprint !== r.fingerprint || previous.changeId !== r.changeId
          || m.changeSets.find(s => s.id === previous.changeSetId)?.sessionId !== r.sessionId) {
          throw new ChangeError("PROTOCOL_ERROR", "相同执行 ID 的参数不同。");
        }
        return copy(previous);
      }
      const change = m.changes.find(c => c.id === r.changeId && c.pathKey === r.pathKey && unresolved(c)
        && m.changeSets.find(s => s.id === c.changeSetId)?.sessionId === r.sessionId);
      if (!change || change.revision !== r.expectedRevision) { throw new ChangeError("STALE_REVISION", "目标文件已更新。"); }
      if (m.operations.some(op => op.pathKey === r.pathKey && op.status === "prepared")) {
        throw new ChangeError("TOOL_RESULT_UNKNOWN", "仍有尚未稳定的文件提交。");
      }
      const current = stateOf(frozen), now = Date.now();
      const op: EditOperation = { invocationId: r.invocationId, fingerprint: r.fingerprint, changeId: change.id,
        changeSetId: change.changeSetId, path: change.path, pathKey: change.pathKey,
        agentId: "user", toolCallId: r.toolCallId, toolName: r.toolName, taskId: r.taskId, action: "keep_current",
        revertsOperationId: null, before: current, after: current, observed: current,
        preparedAt: now, committedAt: now, status: "applied" };
      for (const old of m.operations.filter(old => old.changeId === change.id && old.status === "recovery_conflict" && !old.resolvedBy)) {
        old.resolvedBy = op.invocationId;
      }
      m.operations.push(op); change.operationIds.push(op.invocationId);
      if (!change.taskIds.includes(r.taskId)) { change.taskIds.push(r.taskId); }
      if (!change.agentIds.includes("user")) { change.agentIds.push("user"); }
      change.status = "kept"; change.conflictReason = null; change.lastTaskId = r.taskId;
      this.touch(m, change); this.closeResolvedSet(m, change.changeSetId);
      await this.store.save(m, frozen.bytes === null ? new Map() : new Map([[current.blobRef!, frozen.bytes]]));
      return copy(op);
    });
  }

  settle(invocationId: string, observed: FileVersion, conflictReason?: string, notApplied = false): Promise<EditOperation> {
    const frozen = frozenVersion(observed);
    return this.serial(() => this.settleNow(invocationId, frozen, conflictReason, notApplied));
  }

  private async settleNow(invocationId: string, frozen: FileVersion, conflictReason?: string, notApplied = false): Promise<EditOperation> {
      const m = await this.store.load();
      const op = m.operations.find(item => item.invocationId === invocationId);
      if (!op) { throw new ChangeError("UNKNOWN_INVOCATION", "找不到待核对操作。"); }
      if (op.status !== "prepared") { return copy(op); }
      const change = m.changes.find(c => c.id === op.changeId)!;
      const actual = stateOf(frozen);
      if (!conflictReason && sameContent(actual, op.after) && !(notApplied && sameContent(actual, op.before))) {
        op.status = "applied"; op.committedAt = Math.max(Date.now(), op.preparedAt);
        change.after = op.after; change.kind = this.kind(change.before, change.after);
        change.status = op.action === "keep" ? "kept" : op.action === "undo" ? "undone"
          : sameContent(change.before, change.after) ? "net_zero" : "pending";
        change.conflictReason = null; change.lastTaskId = op.taskId;
      } else if (!conflictReason && sameContent(actual, op.before)) {
        op.status = "aborted";
        change.status = sameContent(change.before, change.after) ? "net_zero" : "pending";
      } else {
        op.status = "recovery_conflict"; op.observed = actual;
        change.after = op.after; change.kind = this.kind(change.before, change.after);
        change.status = "conflict"; change.conflictReason = conflictReason ?? "RECOVERY_CONFLICT";
      }
      this.touch(m, change);
      this.closeResolvedSet(m, change.changeSetId);
      const blobs = new Map<string, Buffer>();
      if (op.observed && frozen.bytes !== null) { blobs.set(actual.blobRef!, frozen.bytes); }
      await this.store.save(m, blobs);
      return copy(op);
  }

  // 重启仅核对 prepared，不重放写入；单个读取失败不会把未知操作误报 aborted。
  recover(read: (path: string) => Promise<FileVersion>): Promise<EditOperation[]> {
    return this.serial(async () => {
      const m = await this.store.load();
      const results: EditOperation[] = [];
      for (const op of m.operations.filter(item => item.status === "prepared")) {
        results.push(await this.settleNow(op.invocationId, await read(op.path)));
      }
      return results;
    });
  }

  lastEdit(m: Manifest, changeId: string): EditOperation | undefined {
    const stack: EditOperation[] = [];
    for (const op of m.operations.filter(item => item.changeId === changeId && item.status === "applied")) {
      if (op.action === "edit") { stack.push(op); }
      else if (op.action === "revert" && stack[stack.length - 1]?.invocationId === op.revertsOperationId) { stack.pop(); }
    }
    return stack[stack.length - 1];
  }
  private kind(before: FileState, after: FileState): FileChange["kind"] {
    return !before.exists ? "created" : !after.exists ? "deleted" : "modified";
  }
  private touch(m: Manifest, change: FileChange): void {
    m.revision++; change.revision = m.revision; change.updatedAt = Math.max(Date.now(), change.updatedAt);
    const set = m.changeSets.find(s => s.id === change.changeSetId)!;
    set.revision = m.revision; set.updatedAt = Math.max(change.updatedAt, set.updatedAt);
  }
  private closeResolvedSet(m: Manifest, id: string): void {
    if (m.changes.some(c => c.changeSetId === id && unresolved(c))
      || m.operations.some(op => op.changeSetId === id && unsettled(op))) { return; }
    const set = m.changeSets.find(s => s.id === id)!;
    set.closedAt = Math.max(Date.now(), set.updatedAt);
  }
}
