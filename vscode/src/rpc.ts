// JSON Lines RPC connection to the Agent Core (same protocol as the IntelliJ Shell).
// 与 Agent Core 的 JSON Lines RPC 连接（与 IntelliJ Shell 同一协议）。

import { ChildProcessWithoutNullStreams, spawn } from "child_process";
import { dirname } from "path";
import { EventEmitter } from "events";

export interface RpcMessage {
  id?: string;
  method?: string;
  params?: Record<string, unknown>;
  ok?: boolean;
  result?: Record<string, unknown>;
  error?: { code?: string; message?: string };
}

interface Pending {
  resolve: (message: RpcMessage) => void;
  reject: (error: Error) => void;
}

export interface SpawnOptions {
  python?: string;
  coreHome?: string;
  executable?: string;
  projectId: string;
  dataDir: string;
}

export class RpcConnection extends EventEmitter {
  private readonly process: ChildProcessWithoutNullStreams;
  private readonly pending = new Map<string, Pending>();
  private buffer = "";
  private nextId = 0;
  private disposed = false;
  private closeReason?: Error;
  private hello?: Record<string, unknown>;

  constructor(options: SpawnOptions) {
    super();
    const args = ["--project-id", options.projectId, "--data-dir", options.dataDir];
    if (options.executable) {
      this.process = spawn(options.executable, args, {
        cwd: dirname(options.executable),
        env: { ...process.env, PYTHONIOENCODING: "utf-8" },
      });
    } else {
      const coreHome = options.coreHome ?? "";
      this.process = spawn(
        options.python ?? "python3",
        ["-m", "agent_core", ...args],
        {
          cwd: coreHome,
          env: {
            ...process.env,
            PYTHONPATH: `${coreHome}/src`,
            PYTHONIOENCODING: "utf-8",
          },
        },
      );
    }
    this.process.stdout.setEncoding("utf-8");
    this.process.stdout.on("data", (chunk: string) => this.onData(chunk));
    this.process.stderr.setEncoding("utf-8");
    this.process.stderr.on("data", (chunk: string) => this.emit("stderr", chunk));
    this.process.on("error", (error) => this.close(error));
    this.process.stdin.on("error", (error) => this.close(error));
    this.process.stdout.on("error", (error) => this.close(error));
    this.process.stderr.on("error", (error) => this.close(error));
    this.process.stdout.on("end", () => this.close(new Error("Agent Core 输出流已关闭")));
    this.process.on("exit", (code) => this.close(new Error(`Agent Core 已退出（${code}）`), code));
  }

  private onData(chunk: string): void {
    if (this.closeReason) { return; }
    this.buffer += chunk;
    let index = this.buffer.indexOf("\n");
    while (index >= 0) {
      const line = this.buffer.slice(0, index).trim();
      this.buffer = this.buffer.slice(index + 1);
      if (line) {
        this.dispatch(line);
      }
      index = this.buffer.indexOf("\n");
    }
  }

  private dispatch(line: string): void {
    let message: RpcMessage;
    try {
      message = JSON.parse(line) as RpcMessage;
    } catch {
      this.emit("stderr", `drop invalid frame: ${line.slice(0, 200)}`);
      return;
    }
    if (!message || typeof message !== "object" || Array.isArray(message) || this.closeReason) { return; }
    if (message.method) {
      if (message.method === "core/hello") { this.hello = message.params ?? {}; }
      this.emit("notification", message);
      return;
    }
    if (message.id) {
      const pending = this.pending.get(message.id);
      if (!pending) {
        return;
      }
      this.pending.delete(message.id);
      if (message.ok === false) {
        const text = message.error?.message ?? "rpc request failed";
        pending.reject(new Error(text));
      } else {
        pending.resolve(message);
      }
    }
  }

  coreHello(timeoutMs = 10000): Promise<Record<string, unknown>> {
    if (this.closeReason) { return Promise.reject(this.closeReason); }
    if (this.hello) { return Promise.resolve(this.hello); }
    return new Promise((resolve, reject) => {
      const cleanup = (): void => { clearTimeout(timer); this.off("notification", onMessage); this.off("closed", onExit); };
      const onMessage = (message: RpcMessage): void => {
        if (message.method === "core/hello") { cleanup(); resolve(this.hello ?? {}); }
      };
      const onExit = (): void => { cleanup(); reject(this.closeReason ?? new Error("Core 连接已关闭")); };
      const timer = setTimeout(() => { cleanup(); reject(new Error("等待 Core 握手超时")); }, timeoutMs);
      this.on("notification", onMessage); this.on("closed", onExit);
    });
  }

  request(method: string, params: Record<string, unknown>, timeoutMs?: number): Promise<RpcMessage> {
    if (this.closeReason) { return Promise.reject(this.closeReason); }
    const id = `req-${++this.nextId}`;
    return new Promise<RpcMessage>((resolve, reject) => {
      const line = `${JSON.stringify({ id, method, params })}\n`;
      const timer = timeoutMs === undefined ? undefined : setTimeout(() => {
        this.pending.delete(id); reject(new Error(`RPC 确认超时：${method}`));
      }, timeoutMs);
      this.pending.set(id, {
        resolve: message => { if (timer) { clearTimeout(timer); } resolve(message); },
        reject: error => { if (timer) { clearTimeout(timer); } reject(error); },
      });
      this.write(line);
    });
  }

  notify(method: string, params: Record<string, unknown>): void {
    if (!this.closeReason) { this.write(`${JSON.stringify({ method, params })}\n`); }
  }

  private write(line: string): void {
    if (this.closeReason) { return; }
    if (this.process.stdin.destroyed || this.process.stdin.writableEnded) {
      this.close(new Error("Agent Core 输入流已关闭"));
      return;
    }
    try {
      this.process.stdin.write(line, (error) => { if (error) { this.close(error); } });
    } catch (error) {
      this.close(error instanceof Error ? error : new Error(String(error)));
    }
  }

  private close(reason: Error, code: number | null = null): void {
    if (this.closeReason) { return; }
    this.closeReason = reason;
    this.buffer = "";
    for (const pending of this.pending.values()) { pending.reject(reason); }
    this.pending.clear();
    // 失败与退出使用同一收尾事件，宿主据此取消该连接的工具。
    try {
      this.emit("closed", reason);
      if (!this.disposed) { this.emit("exit", code, reason); }
    } finally {
      this.process.stdin.destroy();
      this.process.kill();
    }
  }

  isAlive(): boolean {
    return !this.closeReason && !this.disposed && this.process.exitCode === null && !this.process.killed;
  }

  dispose(): void {
    if (this.disposed) { return; }
    this.disposed = true;
    this.close(new Error("Agent Core 连接已释放"));
  }
}
