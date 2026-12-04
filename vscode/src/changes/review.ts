import { ChangeExecutor } from "./executor";
import { EditRequest } from "./journal";
import { ChangeError, copy, hash, Manifest, ReviewAction, ReviewItem, unresolved } from "./model";

export interface ReviewRequest {
  actionId: string;
  sessionId: string;
  changeSetId: string;
  revision: number;
  action: "keep" | "undo" | "keep_current";
  changeId?: string;
}
export interface ReviewResult {
  actionId: string;
  succeeded: number;
  conflicts: number;
  failed: number;
  items: ReviewItem[];
}
const conflictCodes = new Set(["FILE_CHANGED", "DIRTY_DOCUMENT", "DOCUMENT_CHANGED", "TOOL_RESULT_UNKNOWN", "STALE_REVISION"]);

// 调用方已持有项目队列；只核对中断动作已记录的提交，未开始的目标不自动续写。结果持久化后才允许过期清理。
export async function reconcileInterrupted(executor: ChangeExecutor<unknown>): Promise<ReviewResult[]> {
  await executor.ready();
  if (!(await executor.journal.store.load()).reviewActions?.some(a => a.completedAt === null)) { return []; }
  await executor.journal.recover(async path => (await executor.capture(path)).version);
  const m = await executor.journal.store.load(), results: ReviewResult[] = [];
  for (const action of m.reviewActions ?? []) {
    if (action.completedAt !== null) { continue; }
    settle(m, action); results.push(result(action));
  }
  m.revision++; await executor.journal.store.save(m);
  return results;
}
// 只依据已持久化的操作判断结果；没有操作记录的目标视为未开始。
function settle(m: Manifest, action: ReviewAction): void {
  for (const item of action.items.filter(item => item.state === "waiting")) {
    const op = m.operations.find(op => op.invocationId === item.invocationId);
    item.state = op?.status === "applied" ? "succeeded" : op?.status === "recovery_conflict" ? "conflict" : "failed";
    item.errorCode = item.state === "succeeded" ? null : item.state === "conflict" ? "TOOL_RESULT_UNKNOWN" : "ACTION_INTERRUPTED";
  }
  action.completedAt = Math.max(Date.now(), action.createdAt);
}
function result(action: ReviewAction): ReviewResult {
  const items = copy(action.items);
  return { actionId: action.actionId, succeeded: items.filter(i => i.state === "succeeded").length,
    conflicts: items.filter(i => i.state === "conflict").length, failed: items.filter(i => i.state === "failed").length, items };
}

// 仅供本地用户操作：队列与模型文件工具共用，入口不接受路径或快照内容。
export class ChangeReview<T> {
  constructor(private readonly executor: ChangeExecutor<T>,
    private readonly enqueue: <R>(work: () => Promise<R>) => Promise<R>,
    private readonly assertStable: (sessionId: string) => void,
    private readonly confirmCurrent: (path: string) => Promise<boolean> = async () => false) {}

  apply(request: ReviewRequest): Promise<ReviewResult> {
    const frozen = copy(request);
    return this.enqueue(() => this.run(frozen));
  }

  /** 在项目队列内核对中断的审阅动作；结果持久化后才允许过期清理。 */
  recover(): Promise<ReviewResult[]> { return this.enqueue(() => reconcileInterrupted(this.executor)); }

  private async run(r: ReviewRequest): Promise<ReviewResult> {
    if (!r || ![r.actionId, r.sessionId, r.changeSetId].every(v => typeof v === "string" && v.length > 0 && v.length <= 256)
      || !Number.isSafeInteger(r.revision) || r.revision < 0 || !["keep", "undo", "keep_current"].includes(r.action)
      || (r.action === "keep_current" && !r.changeId)
      || (r.changeId !== undefined && (typeof r.changeId !== "string" || !r.changeId))) {
      throw new ChangeError("INVALID_ARGUMENT", "变更操作参数无效。");
    }
    this.assertStable(r.sessionId);
    await this.executor.ready();
    const fingerprint = hash(Buffer.from(JSON.stringify([r.sessionId, r.changeSetId, String(r.revision), r.action, r.changeId ?? ""])));
    let m = await this.executor.journal.store.load();
    const previous = m.reviewActions?.find(a => a.actionId === r.actionId);
    if (previous) {
      if (previous.fingerprint !== fingerprint) { throw new ChangeError("PROTOCOL_ERROR", "相同 actionId 的参数不同。"); }
      if (previous.completedAt !== null) { return result(previous); }
      // 中断后的重试只核对已记录的提交，未开始的项目不自动续写。
      await this.executor.journal.recover(async path => (await this.executor.capture(path)).version);
      m = await this.executor.journal.store.load();
      const action = m.reviewActions!.find(a => a.actionId === r.actionId)!;
      settle(m, action); await this.save(m);
      return result(action);
    }
    const set = m.changeSets.find(s => s.id === r.changeSetId && s.sessionId === r.sessionId && s.closedAt === null);
    if (!set || set.revision !== r.revision) { throw new ChangeError("STALE_REVISION", "会话变更集合已经更新，请刷新。"); }
    const targets = m.changes.filter(c => c.changeSetId === set.id && unresolved(c) && (r.changeId === undefined || c.id === r.changeId));
    if (!targets.length) { throw new ChangeError("STALE_REVISION", "没有属于当前会话的待处理文件。"); }
    if (m.operations.some(op => op.changeSetId === set.id && op.status === "prepared")) {
      throw new ChangeError("TOOL_RESULT_UNKNOWN", "仍有尚未稳定的文件提交。");
    }
    const action: ReviewAction = { actionId: r.actionId, fingerprint, sessionId: r.sessionId, changeSetId: set.id,
      revision: set.revision, action: r.action, changeId: r.changeId ?? null, createdAt: Date.now(), completedAt: null,
      items: targets.map(c => ({ changeId: c.id, revision: c.revision,
        invocationId: `review:${hash(Buffer.from(JSON.stringify([r.actionId, c.id])))}`, state: "waiting", errorCode: null })) };
    (m.reviewActions ??= []).push(action);
    await this.save(m);
    for (const target of action.items) {
      this.assertStable(r.sessionId);
      let state: ReviewItem["state"] = "succeeded", errorCode: string | null = null;
      try {
        const current = await this.executor.journal.store.load();
        const change = current.changes.find(c => c.id === target.changeId)!;
        if (change.revision !== target.revision || !unresolved(change)) { throw new ChangeError("STALE_REVISION", "目标文件已更新。"); }
        const base: EditRequest = { invocationId: target.invocationId, fingerprint,
          sessionId: r.sessionId, agentId: "user", taskId: `review:${r.actionId}`, toolCallId: "", toolName: `user_${r.action}`,
          path: change.path, pathKey: change.pathKey, action: r.action, changeId: change.id, expectedRevision: target.revision };
        if (r.action === "keep_current") {
          const file = await this.executor.capture(change.path);
          if (!await this.confirmCurrent(change.path)) { throw new ChangeError("PERMISSION_DENIED", "未确认结束跟踪。"); }
          await this.executor.verify(file, () => this.assertStable(r.sessionId));
          await this.executor.journal.acceptCurrent(base, file.version);
        } else {
          if (change.status === "conflict") { throw new ChangeError("FILE_CHANGED", "请先处理文件冲突。"); }
          const restore = await this.executor.restoreRequest(base, r.action, change.id, target.revision);
          const file = await this.executor.capture(change.path);
          await this.executor.apply(restore.request, file, restore.after, {
            check: () => this.assertStable(r.sessionId), committed: () => {},
          });
        }
      } catch (error) {
        errorCode = error instanceof ChangeError ? error.code : "FILE_IO_ERROR";
        state = conflictCodes.has(errorCode) ? "conflict" : "failed";
      }
      m = await this.executor.journal.store.load();
      const saved = m.reviewActions!.find(a => a.actionId === r.actionId)!;
      Object.assign(saved.items.find(i => i.changeId === target.changeId)!, { state, errorCode });
      await this.save(m);
    }
    m = await this.executor.journal.store.load();
    const completed = m.reviewActions!.find(a => a.actionId === r.actionId)!;
    completed.completedAt = Math.max(Date.now(), completed.createdAt);
    await this.save(m);
    return result(completed);
  }
  private async save(m: Manifest): Promise<void> { m.revision++; await this.executor.journal.store.save(m); }
}
