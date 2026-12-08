// 项目级工具执行队列；不依赖 Webview，取消与幂等按连接及调用实例隔离。
import { createHash, randomUUID } from "crypto";
import { ChangeError } from "./changes/model";

export interface ToolRequest {
  toolCallId?: string;
  invocationId?: string;
  taskId?: string;
  sessionId?: string;
  agentId?: string;
  toolName?: string;
  permission?: string;
  editReviewMode?: string;
  executionTimeoutSec?: number;
  // Core-normalised decision for a command: mode argv|shell, executable, args, cwd.
  // Core 归一化后的命令决定：mode argv|shell、executable、args、cwd。
  execution?: Record<string, unknown>;
  params?: Record<string, unknown>;
}

export type ToolReply = Record<string, unknown> & { ok: boolean; state: string };
type Send = (method: string, params: Record<string, unknown>) => void;
type Stage = "queued" | "awaiting_approval" | "running";
const READ_ONLY = new Set(["read_file", "list_dir", "search_code", "git_log", "git_diff", "diagnostics"]);

export class ToolFailure extends Error {
  constructor(readonly code: string, message: string, readonly state = "failed") {
    super(message);
  }
}

export class ToolContext {
  readonly controller = new AbortController();
  stage: Stage = "queued";
  committed = false;
  readonly persistentId: string;
  readonly fingerprint: string;
  readonly changeRefs: string[] = [];
  // Structured facts about a command run; only approved profiles produce them.
  // 命令执行的结构化事实；只有已批准的档案会产生。
  verification?: Record<string, unknown>;
  private executionTimer?: ReturnType<typeof setTimeout>;
  private phaseTimer?: ReturnType<typeof setTimeout>;
  private phaseInitialized = false;
  constructor(readonly request: ToolRequest, private readonly emit: (stage: Stage) => void) {
    this.persistentId = request.invocationId || randomUUID();
    this.fingerprint = createHash("sha256").update(canonical(request)).digest("hex");
    this.setStage("queued");
  }
  get signal(): AbortSignal { return this.controller.signal; }
  check(): void {
    if (this.signal.aborted) {
      throw new ToolFailure("CANCELLED", "工具已取消，未提交文件改动。", "not_executed");
    }
  }
  setStage(stage: Stage): void {
    if ((this.stage === "running" && stage !== "running") ||
        (this.stage === "awaiting_approval" && stage === "queued")) {
      throw new ToolFailure("PROTOCOL_ERROR", "工具阶段不允许倒退。");
    }
    if (this.phaseInitialized && this.stage === stage) { return; }
    this.phaseInitialized = true;
    clearTimeout(this.phaseTimer);
    this.stage = stage;
    if (stage !== "running") {
      this.phaseTimer = setTimeout(() => this.cancel(), (stage === "queued" ? 900 : 1800) * 1000);
    }
    this.emit(stage);
  }
  async approval(ask: (signal: AbortSignal) => Promise<boolean>): Promise<void> {
    this.check();
    this.setStage("awaiting_approval");
    const approved = await ask(this.signal);
    this.check();
    if (!approved) { throw new ToolFailure("PERMISSION_DENIED", "用户拒绝，工具未执行。", "not_executed"); }
  }
  running(): void {
    this.check();
    if (this.stage === "running") { return; }
    this.setStage("running");
    const budget = this.request.executionTimeoutSec;
    const seconds = typeof budget === "number" && Number.isFinite(budget) ? Math.max(1, Math.min(600, budget)) : 30;
    this.executionTimer = setTimeout(() => this.cancel(), seconds * 1000);
  }
  cancel(): void { this.controller.abort(); }
  dispose(): void {
    clearTimeout(this.executionTimer);
    clearTimeout(this.phaseTimer);
  }
}

interface Entry {
  fingerprint: string;
  context: ToolContext;
  started: boolean;
  settled: boolean;
  promise: Promise<ToolReply>;
  resolve: (result: ToolReply) => void;
}
interface ConnectionState {
  entries: Map<string, Entry>;
  cancelledTasks: Set<string>;
  cancelledInvocations: Set<string>;
  closed: boolean;
}

function canonical(value: unknown): string {
  if (Array.isArray(value)) { return `[${value.map(canonical).join(",")}]`; }
  if (value && typeof value === "object") {
    return `{${Object.entries(value).sort(([a], [b]) => a.localeCompare(b))
      .map(([key, item]) => `${JSON.stringify(key)}:${canonical(item)}`).join(",")}}`;
  }
  return JSON.stringify(value) ?? "null";
}

export class ToolExecutions {
  private readonly connections = new WeakMap<object, ConnectionState>();
  private tail: Promise<void> = Promise.resolve();
  private readonly pending = new Set<Entry>();
  private closed = false;

  get isClosed(): boolean { return this.closed; }
  close(): void {
    this.closed = true;
    for (const entry of this.pending) { entry.context.cancel(); }
  }
  enqueueLocal<R>(work: () => Promise<R>): Promise<R> {
    const result = this.tail.then(() => {
      if (this.closed) { throw new ToolFailure("PROJECT_CLOSED", "项目执行队列已关闭。", "not_executed"); }
      return work();
    });
    this.tail = result.then(() => undefined, () => undefined);
    return result;
  }
  hasPending(sessionId: string): boolean {
    return [...this.pending].some(entry => entry.context.request.sessionId === sessionId);
  }

  private state(connection: object): ConnectionState {
    let state = this.connections.get(connection);
    if (!state) {
      state = { entries: new Map(), cancelledTasks: new Set(), cancelledInvocations: new Set(), closed: false };
      this.connections.set(connection, state);
    }
    return state;
  }

  async invoke(request: ToolRequest, connection: object, send: Send,
               run: (context: ToolContext) => Promise<string>): Promise<void> {
    // 排队时固定收到的参数，调用方后续修改不得改变已核对的执行指纹。
    request = JSON.parse(JSON.stringify(request)) as ToolRequest;
    const state = this.state(connection);
    const key = request.invocationId || request.toolCallId || "";
    const identity = { invocationId: request.invocationId, toolCallId: request.toolCallId, taskId: request.taskId };
    const reply = (result: ToolReply): void => send("tool/result", { ...identity, ...result });
    if (!key) {
      reply({ ok: false, state: "not_executed", errorCode: "PROTOCOL_ERROR", error: "缺少调用 ID。" });
      return;
    }
    const fingerprint = createHash("sha256").update(canonical(request)).digest("hex");
    const existing = state.entries.get(key);
    if (existing) {
      reply(existing.fingerprint === fingerprint ? await existing.promise : {
        ok: false, state: "not_executed", errorCode: "PROTOCOL_ERROR", error: "同一调用 ID 的参数发生变化。" });
      return;
    }
    const progress = (stage: Stage): void => {
      if (request.invocationId) { send("tool/progress", { ...identity, stage }); }
    };
    const context = new ToolContext(request, progress);
    let resolve!: (result: ToolReply) => void;
    const promise = new Promise<ToolReply>((done) => { resolve = done; });
    const entry: Entry = { fingerprint, context, started: false, settled: false, promise, resolve };
    state.entries.set(key, entry);
    this.pending.add(entry);
    const finish = (result: ToolReply): void => {
      if (entry.settled) { return; }
      entry.settled = true;
      this.pending.delete(entry);
      context.dispose();
      resolve(result);
    };
    context.signal.addEventListener("abort", () => {
      if (!entry.started) {
        finish({ ok: false, state: "not_executed", errorCode: "CANCELLED", error: "排队任务已取消。" });
      }
    }, { once: true });
    if (this.closed || state.closed || state.cancelledTasks.has(request.taskId || "") || state.cancelledInvocations.has(key)) {
      context.cancel();
    }
    const heartbeat = setInterval(() => progress(context.stage), 5000);
    const execute = async (): Promise<void> => {
      if (entry.settled) { return; }
      entry.started = true;
      try {
        context.check();
        if (request.permission === "deny") {
          throw new ToolFailure("PERMISSION_DENIED", "操作被权限策略拒绝。", "not_executed");
        }
        if (READ_ONLY.has(request.toolName || "")) { context.running(); }
        const result = await run(context);
        if (!context.committed) { context.check(); }
        finish({ ok: true, state: "succeeded", result, changeRefs: context.changeRefs,
          ...(context.verification ? { verification: context.verification } : {}) });
      } catch (error) {
        const failure = error instanceof ToolFailure ? error : undefined;
        const change = error instanceof ChangeError ? error : undefined;
        finish({ ok: false, state: change?.code === "TOOL_RESULT_UNKNOWN" || context.committed ? "unknown" : failure?.state ?? "failed",
          errorCode: failure?.code ?? change?.code ?? (context.committed ? "TOOL_RESULT_UNKNOWN" : "TOOL_FAILED"),
          changeRefs: context.changeRefs,
          // A failed run is still an observation: the exit code belongs in evidence.
          // 失败同样是一次观测：退出码属于证据。
          ...(context.verification ? { verification: context.verification } : {}),
          error: error instanceof Error ? error.message : String(error) });
      }
    };
    if (READ_ONLY.has(request.toolName || "")) {
      void execute();
    } else {
      this.tail = this.tail.then(execute, execute);
    }
    try { reply(await promise); }
    finally { clearInterval(heartbeat); }
  }

  cancel(connection: object, taskId: string, invocationId?: string): void {
    const state = this.state(connection);
    if (!taskId) { return; }
    if (invocationId) { state.cancelledInvocations.add(invocationId); }
    else { state.cancelledTasks.add(taskId); }
    for (const [key, entry] of state.entries) {
      if (!entry.settled && entry.context.request.taskId === taskId && (!invocationId || key === invocationId)) {
        entry.context.cancel();
      }
    }
  }

  disconnect(connection: object): void {
    const state = this.state(connection);
    state.closed = true;
    for (const entry of state.entries.values()) {
      if (!entry.settled) { entry.context.cancel(); }
    }
  }
}
