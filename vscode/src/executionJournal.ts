// Shell-side durable record of command attempts, mirroring the IntelliJ journal.
//
// The Core knows what it *intended* to run; only the shell knows whether the
// process actually started and how it ended. Records are appended before the
// effect boundary, so "no record" can never be read as "did not run". An attempt
// with an intent and no terminal record is reported as ``unknown`` and is never
// replayed.
// Shell 侧的命令尝试记录，与 IntelliJ 端一致。
// Core 只知道「打算执行」，进程是否真的起来、怎么结束的只有 Shell 知道。
// 记录在跨过副作用边界之前写入，因此「没有记录」不能被读成「没有执行」。
// 只有意图没有终态的尝试一律上报为 unknown，绝不自动重放。
import { appendFileSync, existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "fs";
import { dirname, join } from "path";

export const DISPATCHED = "dispatched";
export const UNKNOWN = "unknown";

// Beyond this the file is compacted down to the unresolved attempts; a long
// session must not grow one JSONL file without bound.
// 超过这个大小就压缩到只剩未决记录：长会话不能把单个文件写成无限大。
const MAX_BYTES = 4 * 1024 * 1024;

export interface JournalIdentity {
  invocationId: string;
  taskId?: string;
  sessionId?: string;
}

// One attempt as the reconciler sees it: identity plus the newest known state.
// 核对器看到的单条尝试：身份加最新已知状态。
export interface JournalEntry {
  invocationId: string;
  taskId: string;
  sessionId: string;
  state: string;
  exitCode?: number;
  changeRefs: string[];
  at: number;
}

export class ExecutionJournal {
  readonly file: string;

  constructor(dataDir: string) {
    this.file = join(dataDir, "executions-v1", "journal.jsonl");
  }

  // Written before the process is spawned: from here on an interrupted attempt
  // is visible even if the shell dies a moment later.  Returns ``false`` when the
  // record could not be written, and the caller must then refuse to start the
  // command: the intent is a precondition, not just evidence.
  // 在启动进程之前写入：此后即使 Shell 立刻崩溃，也能看到这条被中断的尝试。
  // 写不进时返回 false，调用方此时必须拒绝启动：意图是前置条件，不只是证据。
  intent(identity: JournalIdentity, execution?: Record<string, unknown>): boolean {
    if (!identity?.invocationId) { return true; }
    const record: Record<string, unknown> = {
      ...base(identity),
      kind: "intent",
      state: DISPATCHED,
    };
    if (execution) {
      for (const key of ["mode", "executable", "command", "cwd", "requestHash", "category"]) {
        const value = execution[key];
        if (typeof value === "string" && value) { record[key] = value; }
      }
      if (Array.isArray(execution.args)) { record.args = execution.args.map(String); }
      const env = execution.env;
      if (env && typeof env === "object" && !Array.isArray(env)) {
        // Values may carry secrets; only the variable names are recorded.
        // 取值可能含密钥，这里只记变量名。
        record.envKeys = Object.keys(env as Record<string, unknown>).sort();
      }
    }
    return this.append(record);
  }

  // Terminal observation. ``state`` uses the same vocabulary as tool/result.
  // 终态观测；状态取值与 tool/result 一致。
  settle(identity: JournalIdentity, state: string, exitCode?: number | null,
         changeRefs: string[] = []): void {
    if (!identity?.invocationId || !state) { return; }
    const record: Record<string, unknown> = { ...base(identity), kind: "terminal", state };
    if (typeof exitCode === "number" && Number.isFinite(exitCode)) { record.exitCode = exitCode; }
    if (changeRefs.length > 0) { record.changeRefs = changeRefs; }
    this.append(record);
    this.compactIfNeeded();
  }

  // Every attempt, newest first, for ``runtime/reconcile`` pages.
  // 全部尝试（最新在前），用于 runtime/reconcile 分页上报。
  recent(limit = 0): JournalEntry[] {
    const all = this.readAll();
    const newest: JournalEntry[] = [];
    for (let index = all.length - 1; index >= 0; index--) {
      newest.push(all[index]);
      if (limit > 0 && newest.length >= limit) { break; }
    }
    return newest;
  }

  // Attempts with an intent but no terminal record, newest first.
  // 有意向但无终态的记录，最新的在前。
  unresolved(): JournalEntry[] {
    return this.readAll().filter(entry => entry.state === DISPATCHED);
  }

  // --------------------------------------------------------------- storage

  private readAll(): JournalEntry[] {
    if (!existsSync(this.file)) { return []; }
    let text: string;
    try {
      text = readFileSync(this.file, "utf8");
    } catch {
      return [];
    }
    // Insertion order keeps the first appearance of an attempt, while the later
    // terminal record only updates its state.
    // 保持首次出现顺序，后面的终态记录只更新状态。
    const merged = new Map<string, JournalEntry>();
    for (const line of text.split(/\r?\n/)) {
      if (!line.trim()) { continue; }
      let record: Record<string, unknown>;
      try {
        record = JSON.parse(line) as Record<string, unknown>;
      } catch {
        // A corrupt line must not hide the intact ones.
        // 单行损坏不能让完好的记录一起消失。
        continue;
      }
      const id = typeof record.invocationId === "string" ? record.invocationId : "";
      if (!id) { continue; }
      let entry = merged.get(id);
      if (!entry) {
        entry = {
          invocationId: id,
          taskId: typeof record.taskId === "string" ? record.taskId : "",
          sessionId: typeof record.sessionId === "string" ? record.sessionId : "",
          state: DISPATCHED,
          changeRefs: [],
          at: typeof record.at === "number" ? record.at : 0,
        };
        merged.set(id, entry);
      }
      if (typeof record.state === "string" && record.state) { entry.state = record.state; }
      if (typeof record.exitCode === "number") { entry.exitCode = record.exitCode; }
      if (Array.isArray(record.changeRefs)) {
        for (const ref of record.changeRefs) {
          if (typeof ref === "string" && !entry.changeRefs.includes(ref)) { entry.changeRefs.push(ref); }
        }
      }
      if (typeof record.at === "number") { entry.at = record.at; }
    }
    return [...merged.values()];
  }

  private append(record: Record<string, unknown>): boolean {
    try {
      mkdirSync(dirname(this.file), { recursive: true });
      appendFileSync(this.file, `${JSON.stringify(record)}\n`, "utf8");
      return true;
    } catch {
      // R03: an intent that cannot be written means the attempt would be
      // invisible after a crash, so the caller must not start the command.
      // Terminal records stay quiet instead: the command already ran and
      // cannot be undone, and a silent miss becomes ``unknown`` by design.
      // 意图写不进就拒绝启动（否则崩溃后无从核对）；终态写不进只能静默——
      // 命令已经跑完无法撤回，漏写会按设计变成 unknown。
      return false;
    }
  }

  // Keeps the newest unresolved attempt of each invocation and drops the rest.
  // 只保留每个调用最新的未决记录，其余丢弃。
  private compactIfNeeded(): void {
    try {
      if (!existsSync(this.file) || statSync(this.file).size <= MAX_BYTES) { return; }
      const keep = this.unresolved();
      const body = keep.map(entry => JSON.stringify({
        invocationId: entry.invocationId,
        taskId: entry.taskId,
        sessionId: entry.sessionId,
        state: entry.state,
        at: entry.at,
        kind: "intent",
      })).join("\n");
      writeFileSync(this.file, body ? `${body}\n` : "", "utf8");
    } catch {
      // Compaction is an optimisation; a failure leaves the journal readable.
      // 压缩只是优化，失败也不影响日志可读。
    }
  }
}

function base(identity: JournalIdentity): Record<string, unknown> {
  return {
    invocationId: identity.invocationId,
    taskId: identity.taskId ?? "",
    sessionId: identity.sessionId ?? "",
    at: Date.now(),
  };
}
