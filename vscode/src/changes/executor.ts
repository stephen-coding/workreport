import { SafeFiles, SafePath, ReadVersions } from "./files";
import { ChangeJournal, EditRequest, FileVersion } from "./journal";
import { ChangeError, EditOperation, FileState, sameContent, snapshot, unresolved } from "./model";

export interface Captured<T> { path: SafePath; version: FileVersion; document: T }
export interface FileAdapter<T> {
  capture(path: SafePath): Promise<T>;
  check(path: SafePath, ticket: T): Promise<void>;
  commit(file: Captured<T>, after: FileVersion, checkCancelled: () => void): Promise<void>;
  checkAfter(file: Captured<T>, after: FileVersion): Promise<void>;
}
export interface CommitControl { check(): void; committed(): void; prepared?(operation: EditOperation): void }
export const versionState = (v: FileVersion): FileState => snapshot(v.bytes, v.charset ?? null, v.bom ?? "", v.attributes ?? {});

// 由项目副作用队列调用；账本与磁盘核对期间不接受同项目的另一次写入。
export class ChangeExecutor<T> {
  readonly versions = new ReadVersions();
  private recovery?: Promise<void>;
  constructor(readonly files: SafeFiles, readonly journal: ChangeJournal, private readonly adapter: FileAdapter<T>) {}

  ready(): Promise<void> {
    if (!this.recovery) {
      this.recovery = this.journal.recover(async path => {
        const file = await this.capture(path);
        return file.version;
      }).then(() => undefined).catch(error => { this.recovery = undefined; throw error; });
    }
    return this.recovery;
  }
  async capture(raw: string): Promise<Captured<T>> {
    const path = await this.files.resolve(raw), document = await this.adapter.capture(path);
    const version = await this.files.read(path.path);
    await this.adapter.check(path, document);
    return { path, version, document };
  }
  remember(taskId: string, agentId: string, file: Captured<T>): void {
    this.versions.remember(taskId, agentId, file.path.pathKey, versionState(file.version));
  }
  checkRead(taskId: string, agentId: string, file: Captured<T>, expectedHash?: string): void {
    this.versions.check(taskId, agentId, file.path.pathKey, versionState(file.version), expectedHash);
  }
  async replay(invocationId: string, fingerprint: string, sessionId: string, recorded?: (operation: EditOperation) => void): Promise<EditOperation | undefined> {
    await this.ready();
    const m = await this.journal.store.load(), op = m.operations.find(item => item.invocationId === invocationId);
    if (!op) { return undefined; }
    if (op.fingerprint !== fingerprint || m.changeSets.find(s => s.id === op.changeSetId)?.sessionId !== sessionId) {
      throw new ChangeError("PROTOCOL_ERROR", "相同执行 ID 的参数或会话不同。");
    }
    recorded?.(op);
    return this.completed(op);
  }
  private completed(op: EditOperation): EditOperation {
    if (op.status === "applied") { return op; }
    throw new ChangeError(op.status === "aborted" ? "OPERATION_ABORTED" : "TOOL_RESULT_UNKNOWN",
      "该调用已记录为未应用或待核对，不会自动重试写入。");
  }
  async verify(file: Captured<T>, checkCancelled: () => void): Promise<void> {
    checkCancelled();
    await this.adapter.check(file.path, file.document);
    const current = await this.files.read(file.path.path);
    if (!sameContent(versionState(current), versionState(file.version)) ||
        JSON.stringify(current.attributes ?? {}) !== JSON.stringify(file.version.attributes ?? {})) {
      throw new ChangeError("FILE_CHANGED", "文件或属性在确认期间发生变化，请重新读取。");
    }
    await this.adapter.check(file.path, file.document);
    checkCancelled();
  }
  async apply(request: EditRequest, file: Captured<T>, after: FileVersion, control: CommitControl): Promise<EditOperation> {
    await this.ready();
    await this.verify(file, () => control.check());
    const prepared = await this.journal.prepare(request, file.version, after);
    control.prepared?.(prepared.operation);
    if (prepared.replay) { return this.completed(prepared.operation); }
    let failure: unknown, submitted = false, conflict: string | undefined;
    try {
      await this.verify(file, () => control.check());
      if (request.action !== "keep") { await this.adapter.commit(file, after, () => control.check()); }
      submitted = true;
      control.committed();
      try { await this.adapter.checkAfter(file, after); }
      catch (error) { failure = error; conflict = "DOCUMENT_CHANGED"; }
    } catch (error) { failure = error; }
    let op: EditOperation;
    try {
      const observed = await this.files.read(file.path.path);
      if (!sameContent(versionState(observed), versionState(file.version))) { control.committed(); }
      op = await this.journal.settle(request.invocationId, observed, conflict, !submitted);
    } catch (error) {
      throw new ChangeError("TOOL_RESULT_UNKNOWN", `提交后核对或持久化失败，保留日志等待恢复：${String(error)}`);
    }
    if (op.status === "applied" && !failure && submitted) {
      this.versions.remember(request.taskId, request.agentId, file.path.pathKey, op.after);
      return op;
    }
    if (failure) { throw failure; }
    throw new ChangeError(op.status === "recovery_conflict" ? "FILE_CHANGED" : "WRITE_NOT_APPLIED", "实际文件与目标不一致，请查看变更记录。");
  }
  async restoreRequest(base: EditRequest, action: "revert" | "undo" | "keep", changeId?: string, revision?: number): Promise<{ request: EditRequest; after: FileVersion }> {
    await this.ready();
    const m = await this.journal.store.load();
    const change = m.changes.find(c => c.pathKey === base.pathKey && unresolved(c) &&
      m.changeSets.find(s => s.id === c.changeSetId)?.sessionId === base.sessionId);
    if (!change || (changeId !== undefined && change.id !== changeId) || (revision !== undefined && change.revision !== revision)) {
      throw new ChangeError("STALE_REVISION", "没有属于当前会话的待处理变更，或变更版本已经更新。");
    }
    const previous = action === "revert" ? this.journal.lastEdit(m, change.id) : undefined;
    if (action === "revert" && !previous) { throw new ChangeError("NO_REVERTIBLE_OPERATION", "没有可回退的编辑。"); }
    const target = action === "keep" ? change.after : previous?.before ?? change.before;
    return { request: { ...base, action, changeId: change.id, expectedRevision: change.revision, revertsOperationId: previous?.invocationId },
      after: { bytes: await this.journal.store.bytes(target), charset: target.charset, bom: target.bom, attributes: target.attributes } };
  }
}
