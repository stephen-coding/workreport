// Shell-side tool implementations for tool/invoke (files, search, git, edits).
// tool/invoke 的 Shell 侧工具实现（文件、搜索、Git、编辑）。

import { execFile, spawn, ChildProcess } from "child_process";
import { promises as fs } from "fs";
import { basename, isAbsolute, relative, resolve, sep } from "path";
import { promisify } from "util";
import * as vscode from "vscode";
import { RpcConnection } from "./rpc";
import { confirmAction, confirmEdit } from "./diff";
import { t } from "./strings";
import { ToolContext, ToolExecutions, ToolFailure, ToolRequest } from "./toolExecution";
import { ChangeExecutor } from "./changes/executor";
import { SafeFiles } from "./changes/files";
import { ChangeJournal, EditRequest, FileVersion } from "./changes/journal";
import { ChangeStore } from "./changes/store";
import { ChangeError, copy, EditOperation, unsettled } from "./changes/model";
import { decodeText, encodeText } from "./changes/text";
import { DocumentTicket, VscodeFiles } from "./changes/vscodeFiles";
import { ChangeReview, reconcileInterrupted, ReviewRequest, ReviewResult } from "./changes/review";
import { changeSummary, ReviewSummary } from "./changes/summary";
import { ExecutionJournal, JournalIdentity } from "./executionJournal";
import { verificationMode, verificationProfiles, VERIFY_OFF } from "./settings";

const execFileAsync = promisify(execFile);
const MAX_FILE_BYTES = 512 * 1024;
const MAX_LIST_ENTRIES = 300;
const MAX_SEARCH_RESULTS = 50;
const MAX_DIFF_CHARS = 20000;
const DEFAULT_COMMAND_TIMEOUT_SEC = 120;
const MAX_COMMAND_TIMEOUT_SEC = 600;
// Keep the tail of long output: failures sit at the end.
// 长输出保留尾部：失败信息都在末尾。
const MAX_OUTPUT_CHARS = 8000;
const HEAD_OUTPUT_CHARS = 3200;
const MAX_CAPTURE_BYTES = 2 * 1024 * 1024;
const MAX_DIAGNOSTICS = 50;
const SKIP_DIRS = new Set([".git", "node_modules", "target", "dist", "out", "build", ".idea"]);

interface DiagnosticItem {
  file: string;
  line: number;
  column: number;
  severity: string;
  message: string;
  source: string;
}

export interface ChangeDiff {
  path: string;
  kind: string;
  status: string;
  before: string;
  after: string;
  current?: string;
}

// One normalized launch: a direct executable with its full argv (the executable is
// argv[0], exactly as it appears on a command line), or one shell line. The Core
// decides which; this side only starts it.
// 归一化后的启动方式：直接启动（argv[0] 就是可执行文件，与命令行一致），或一整行
// shell 命令。由 Core 决定，本侧只负责启动。
interface Launch {
  mode: "argv" | "shell";
  executable: string;
  argv: string[];
  command: string;
  cwd: string;
  display: string;
  descriptor: Record<string, unknown>;
}

// What the process actually did. Resolved even when it never started, so the
// caller can always tell "did not run" apart from "ran and failed".
// 进程实际发生了什么。即使从未启动也会得到结果，调用方总能区分「没跑」与「跑了但失败」。
interface ExecOutcome {
  text: string;
  exitCode: number | null;
  timedOut: boolean;
  aborted: boolean;
  spawnError?: string;
}

export class ToolRunner {
  private readonly executions = new ToolExecutions();
  private readonly journal: ExecutionJournal;
  private changes?: Promise<ChangeExecutor<DocumentTicket>>;
  private syncReview?: (sessionId: string, connection: RpcConnection) => Promise<void>;
  // 写后审阅（默认）在 Core 支持账本能力时跳过逐次预览；删除始终单独确认。
  private afterApply = true;
  private reviewSupported = false;

  setReviewSync(sync: (sessionId: string, connection: RpcConnection) => Promise<void>): void { this.syncReview = sync; }
  hasPending(sessionId: string): boolean { return this.executions.hasPending(sessionId); }
  setEditReview(afterApply: boolean, supported: boolean): void {
    this.afterApply = afterApply;
    this.reviewSupported = supported;
  }
  private skipPreview(toolName: string | undefined): boolean {
    return this.afterApply && this.reviewSupported && (toolName === "write_file" || toolName === "edit_file");
  }

  constructor(private readonly projectRoot: string, private readonly dataDir: string) {
    this.journal = new ExecutionJournal(dataDir);
  }

  private changeService(): Promise<ChangeExecutor<DocumentTicket>> {
    if (!this.changes) {
      this.changes = SafeFiles.open(this.projectRoot).then(files => {
        const identity = process.platform === "win32" ? files.root.toLowerCase() : files.root;
        return new ChangeExecutor(files, new ChangeJournal(new ChangeStore(this.dataDir, identity)), new VscodeFiles(files));
      }).catch(error => { this.changes = undefined; throw error; });
    }
    return this.changes;
  }

  dispose(): void { this.executions.close(); }

  reviewSummary(sessionId: string): Promise<ReviewSummary> {
    return this.executions.enqueueLocal(async () => {
      const service = await this.changeService();
      await service.ready();
      // 摘要读取同时是恢复入口：只核对中断审阅动作已记录的提交，未开始的目标不续写。
      await reconcileInterrupted(service);
      return changeSummary(await service.journal.store.load(), sessionId);
    });
  }

  async reviewChanges(request: ReviewRequest, sessionBusy: (sessionId: string) => boolean,
    confirmCurrent: (path: string) => Promise<boolean> = async () => false): Promise<ReviewResult> {
    const frozen = copy(request);
    const service = await this.changeService();
    return new ChangeReview(service, work => this.executions.enqueueLocal(work), sessionId => {
      if (this.executions.isClosed || sessionBusy(sessionId) || this.executions.hasPending(sessionId)) {
        throw new ChangeError("SESSION_BUSY", "任务仍在执行或等待取消确认。");
      }
    }, confirmCurrent).apply(frozen);
  }

  // 只读两侧快照；冲突或未稳定时额外附上当前文件，便于 Diff 右侧显示真实内容。
  changeDiff(sessionId: string, changeId: string): Promise<ChangeDiff> {
    return this.executions.enqueueLocal(async () => {
      const service = await this.changeService();
      await service.ready();
      const store = service.journal.store, manifest = await store.load();
      const change = manifest.changes.find(item => item.id === changeId);
      if (!change) { throw new ChangeError("INVALID_ARGUMENT", "找不到该变更记录。"); }
      if (!manifest.changeSets.some(set => set.id === change.changeSetId && set.sessionId === sessionId)) {
        throw new ChangeError("PERMISSION_DENIED", "该变更不属于当前会话。");
      }
      const side = async (state: EditOperation["before"]): Promise<string> => {
        const bytes = await store.bytes(state);
        if (bytes === null) { return ""; }
        try { return decodeText(bytes).text; }
        catch { return "（二进制或多字节编码内容，无法文本预览）"; }
      };
      const uncertain = change.status === "conflict"
        || manifest.operations.some(op => op.changeId === change.id && unsettled(op));
      let current: string | undefined;
      if (uncertain) {
        try {
          const file = await service.capture(change.path);
          if (file.version.bytes) { current = decodeText(file.version.bytes).text; }
        } catch { /* 文件已不可读时仍能看两侧快照。 */ }
      }
      return { path: change.path, kind: change.kind, status: change.status,
        before: await side(change.before), after: await side(change.after), current };
    });
  }

  async onToolInvoke(request: ToolRequest, connection: RpcConnection): Promise<void> {
    const sessionId = request.sessionId;
    const mutation = ["write_file", "edit_file", "delete_file", "revert_file"].includes(request.toolName ?? "");
    let result: Record<string, unknown> | undefined;
    await this.executions.invoke(request, connection,
      (method, params) => {
        if (method === "tool/result") {
          // 保留旧 Core 支持的请求式结果，新 Core 也接受该格式。
          result = params;
        } else { connection.notify(method, params); }
      },
      (context) => this.run(context.request.toolName ?? "", context.request.params ?? {},
        context.request.permission ?? "preview", context));
    if (result) { void connection.request("tool/result", result).catch(() => this.executions.disconnect(connection)); }
    if (mutation && sessionId && this.syncReview) {
      // 摘要不占文件临界区，也不延长已完成工具的执行预算。
      try { await this.syncReview(sessionId, connection); }
      catch { /* 同步入口已报告错误，不能把真实落盘结果改成未执行。 */ }
    }
  }

  cancel(connection: RpcConnection, taskId: string, invocationId?: string): void {
    this.executions.cancel(connection, taskId, invocationId);
  }

  disconnect(connection: RpcConnection): void {
    this.executions.disconnect(connection);
  }

  private async run(
    toolName: string,
    args: Record<string, unknown>,
    permission: string,
    context: ToolContext,
  ): Promise<string> {
    switch (toolName) {
      case "read_file":
        return this.readFile(args, context);
      case "list_dir":
        return this.listDir(args);
      case "search_code":
        return this.searchCode(args);
      case "git_log":
        return this.gitLog(args);
      case "git_diff":
        return this.gitDiff(args);
      case "write_file":
      case "edit_file":
      case "delete_file":
      case "revert_file":
        return this.changeFile(args, permission, context);
      case "run_command":
        return this.runCommand(args, permission, context);
      case "diagnostics":
        return this.diagnostics(args);
      default:
        throw new Error(`未知工具: ${toolName}`);
    }
  }

  // ---------------------------------------------------------------- helpers

  private resolvePath(raw: unknown): string {
    const text = typeof raw === "string" ? raw.trim() : "";
    if (!text) {
      throw new Error("缺少参数 path");
    }
    const root = resolve(this.projectRoot);
    const candidate = resolve(isAbsolute(text) ? text : resolve(root, text));
    if (candidate !== root && !candidate.startsWith(root + sep)) {
      throw new Error("路径无效或越出项目根目录");
    }
    return candidate;
  }

  private relativeLabel(path: string): string {
    return relative(resolve(this.projectRoot), path).split(sep).join("/") || basename(path);
  }

  private numberArg(args: Record<string, unknown>, key: string): number | undefined {
    const value = args[key];
    const parsed = typeof value === "number" ? value : Number(value);
    return Number.isFinite(parsed) ? parsed : undefined;
  }

  private stringArg(args: Record<string, unknown>, key: string): string {
    const value = args[key];
    return typeof value === "string" ? value : "";
  }

  private async git(argsList: string[]): Promise<string> {
    try {
      const { stdout } = await execFileAsync("git", argsList, {
        cwd: this.projectRoot,
        maxBuffer: 8 * 1024 * 1024,
      });
      return stdout;
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      throw new Error(`git ${argsList[0]} 失败: ${message}`);
    }
  }

  // ------------------------------------------------------------------ tools

  private async readFile(args: Record<string, unknown>, context: ToolContext): Promise<string> {
    const service = await this.changeService();
    const file = await service.capture(this.stringArg(args, "path"));
    if (file.version.bytes === null) { throw new ChangeError("FILE_NOT_FOUND", "文件不存在。"); }
    const text = decodeText(file.version.bytes).text;
    context.check();
    service.remember(context.request.taskId || "legacy", context.request.agentId || "legacy", file);
    if (!text) {
      return "（空文件）";
    }
    const lines = text.split(/\r?\n/);
    if (lines.length > 0 && lines[lines.length - 1] === "") {
      lines.pop();
    }
    const start = Math.max(1, this.numberArg(args, "start_line") ?? 1);
    const end = Math.min(lines.length, this.numberArg(args, "end_line") ?? lines.length);
    if (start > lines.length || start > end) {
      return `（无匹配行；文件共 ${lines.length} 行）`;
    }
    const output: string[] = [];
    for (let index = start; index <= end; index += 1) {
      output.push(`${index}→${lines[index - 1]}`);
    }
    return output.join("\n");
  }

  private async listDir(args: Record<string, unknown>): Promise<string> {
    const dir = args.path ? this.resolvePath(args.path) : resolve(this.projectRoot);
    const entries = await fs.readdir(dir, { withFileTypes: true });
    const names = entries
      .sort((left, right) => left.name.localeCompare(right.name))
      .slice(0, MAX_LIST_ENTRIES)
      .map((entry) => (entry.isDirectory() ? `${entry.name}/` : entry.name));
    return names.length > 0 ? names.join("\n") : "（空目录）";
  }

  private async searchCode(args: Record<string, unknown>): Promise<string> {
    const pattern = this.stringArg(args, "pattern");
    if (!pattern) {
      throw new Error("缺少参数 pattern");
    }
    let expression: RegExp;
    try {
      expression = new RegExp(pattern, "u");
    } catch (error) {
      throw new Error(`正则表达式无效: ${String(error)}`);
    }
    const root = args.path ? this.resolvePath(args.path) : resolve(this.projectRoot);
    const limit = Math.min(200, this.numberArg(args, "max_results") ?? MAX_SEARCH_RESULTS);
    const results: string[] = [];

    const walk = async (directory: string): Promise<void> => {
      if (results.length >= limit) {
        return;
      }
      const entries = await fs.readdir(directory, { withFileTypes: true });
      for (const entry of entries) {
        if (results.length >= limit) {
          return;
        }
        if (entry.name.startsWith(".") && entry.isDirectory()) {
          continue;
        }
        const fullPath = resolve(directory, entry.name);
        if (entry.isDirectory()) {
          if (!SKIP_DIRS.has(entry.name)) {
            await walk(fullPath);
          }
          continue;
        }
        if (!entry.isFile()) {
          continue;
        }
        let text: string;
        try {
          const stat = await fs.stat(fullPath);
          if (stat.size > MAX_FILE_BYTES) {
            continue;
          }
          text = await fs.readFile(fullPath, "utf-8");
        } catch {
          continue;
        }
        if (text.includes("\u0000")) {
          continue;
        }
        const lines = text.split(/\r?\n/);
        for (let index = 0; index < lines.length; index += 1) {
          if (expression.test(lines[index])) {
            results.push(`${this.relativeLabel(fullPath)}:${index + 1}: ${lines[index].trim().slice(0, 200)}`);
            if (results.length >= limit) {
              return;
            }
          }
        }
      }
    };

    await walk(root);
    return results.length > 0 ? results.join("\n") : "（无匹配结果）";
  }

  private async gitLog(args: Record<string, unknown>): Promise<string> {
    const start = this.stringArg(args, "start_date");
    const end = this.stringArg(args, "end_date");
    if (!start || !end) {
      throw new Error("缺少参数 start_date / end_date（yyyy-MM-dd）");
    }
    if (end < start) {
      throw new Error("end_date 早于 start_date");
    }
    const nextDay = new Date(`${end}T00:00:00Z`);
    nextDay.setUTCDate(nextDay.getUTCDate() + 1);
    const until = nextDay.toISOString().slice(0, 10);
    const output = await this.git([
      "log",
      `--since=${start} 00:00:00`,
      `--until=${until} 00:00:00`,
      "--date=short",
      "--pretty=format:%h|%an|%ad|%s",
    ]);
    if (!output.trim()) {
      return "（该时间范围内没有提交记录）";
    }
    return output
      .trim()
      .split(/\r?\n/)
      .map((line) => {
        const [hash, author, date, ...rest] = line.split("|");
        return `${hash}  ${date}  ${author}\n    ${rest.join("|")}`;
      })
      .join("\n");
  }

  private async gitDiff(args: Record<string, unknown>): Promise<string> {
    const path = this.stringArg(args, "path");
    const output = await this.git(path ? ["diff", "--", path] : ["diff"]);
    if (!output.trim()) {
      return "（无未提交变更）";
    }
    return output.length > MAX_DIFF_CHARS
      ? `${output.slice(0, MAX_DIFF_CHARS)}\n...(已截断)`
      : output;
  }

  private async changeFile(args: Record<string, unknown>, permission: string, context: ToolContext): Promise<string> {
    const service = await this.changeService(), call = context.request;
    const sessionId = call.sessionId || `legacy:${call.taskId || "unknown"}`;
    const replay = await service.replay(context.persistentId, context.fingerprint, sessionId, op => this.recordChange(op, context));
    if (replay) { context.committed = true; return this.changeResult(replay, context); }
    const file = await service.capture(this.stringArg(args, "path"));
    const original = file.version.bytes === null ? undefined : decodeText(file.version.bytes);
    if (original) { file.version.charset = original.charset; file.version.bom = original.bom; }
    let request: EditRequest = { invocationId: context.persistentId, fingerprint: context.fingerprint,
      sessionId, taskId: call.taskId || "legacy", agentId: call.agentId || "legacy", toolCallId: call.toolCallId || context.persistentId,
      toolName: call.toolName!, path: file.path.path, pathKey: file.path.pathKey };
    let after: FileVersion;
    if (call.toolName === "revert_file") {
      const restore = await service.restoreRequest(request, "revert");
      request = restore.request; after = restore.after;
    } else {
      if (args.expected_hash !== undefined && typeof args.expected_hash !== "string") {
        throw new ChangeError("FILE_CHANGED", "expected_hash 必须是 SHA-256 字符串。");
      }
      service.checkRead(request.taskId, request.agentId, file, args.expected_hash as string | undefined);
      if (call.toolName !== "write_file" && !original) { throw new ChangeError("FILE_NOT_FOUND", "文件不存在。"); }
      if (call.toolName === "delete_file") {
        after = { bytes: null };
        await context.approval(signal => confirmAction(t("confirm.delete", file.path.path), signal));
      } else {
        let content: string;
        if (call.toolName === "write_file") {
          if (typeof args.content !== "string") { throw new ChangeError("INVALID_ARGUMENT", "缺少参数 content。"); }
          content = args.content;
        } else {
          const oldText = this.stringArg(args, "old_string"), before = original!.text;
          if (!oldText || typeof args.new_string !== "string") { throw new ChangeError("INVALID_ARGUMENT", "old_string 不能为空，new_string 必须是文本。"); }
          const first = before.indexOf(oldText);
          if (first < 0 || (args.replace_all !== true && before.indexOf(oldText, first + 1) >= 0)) {
            throw new ChangeError("EDIT_MATCH_FAILED", "原文不存在或匹配多处，请重新读取并提供唯一上下文。");
          }
          content = args.replace_all === true ? before.split(oldText).join(args.new_string)
            : before.slice(0, first) + args.new_string + before.slice(first + oldText.length);
        }
        after = { bytes: encodeText(content, original), charset: original?.charset ?? "UTF-8", bom: original?.bom ?? "", attributes: file.version.attributes };
        if (permission !== "auto" && !this.skipPreview(call.toolName)) {
          await context.approval(signal => confirmEdit(file.path.path, original?.text ?? "", content, signal));
        }
      }
    }
    context.running();
    const operation = await service.apply(request, file, after, {
      check: () => context.check(), committed: () => { context.committed = true; },
      prepared: op => this.recordChange(op, context),
    });
    return this.changeResult(operation, context);
  }

  private recordChange(operation: EditOperation, context: ToolContext): void {
    if (!context.changeRefs.includes(operation.changeId)) { context.changeRefs.push(operation.changeId); }
  }
  private changeResult(operation: EditOperation, context: ToolContext): string {
    this.recordChange(operation, context);
    return `已完成 ${operation.toolName}: ${operation.path}（已记录可恢复变更）`;
  }

  // ---------------------------------------------------------------- terminal

  // The Core decides *what* runs (mode/executable/args/cwd after its own policy
  // checks); this side only launches it and records what happened. A shell string
  // is always confirmed again, because a wrapper could hide anything.
  // Core 决定跑什么（策略检查后的 mode/executable/args/cwd）；本侧只负责启动并记录。
  // shell 字符串一律重新确认，因为包装脚本可以藏任何东西。
  private async runCommand(args: Record<string, unknown>, permission: string,
                           context: ToolContext): Promise<string> {
    const launch = this.launchOf(args, context.request.execution);
    const stat = await fs.stat(launch.cwd).catch(() => null);
    if (!stat?.isDirectory()) {
      throw new ToolFailure("INVALID_ARGUMENT", `工作目录不存在: ${this.relativeLabel(launch.cwd)}`,
        "not_executed");
    }
    const requested = this.numberArg(args, "timeout_sec") ?? DEFAULT_COMMAND_TIMEOUT_SEC;
    const timeoutSec = Math.min(
      MAX_COMMAND_TIMEOUT_SEC,
      Math.max(1, Math.floor(requested)),
    );
    // Only allowlisted commands arrive as "auto"; everything else asks first.
    // 只有白名单内的命令会是 auto，其余都会先弹窗确认。
    if (permission !== "auto") {
      await context.approval((signal) => confirmAction(
        t("confirm.command", this.relativeLabel(launch.cwd), launch.display), signal));
    }
    context.running();
    const identity: JournalIdentity = {
      invocationId: context.request.invocationId ?? "",
      taskId: context.request.taskId,
      sessionId: context.request.sessionId,
    };
    // Written before the process exists: from here on an interrupted attempt is visible.
    // A journal that cannot be written refuses the launch instead of running blind:
    // after a crash there would be nothing to reconcile (R03).
    // 在进程存在之前写入：此后被中断的尝试也能看到。
    // 写不进日志就拒绝启动：否则崩溃后没有任何记录可供核对。
    if (!this.journal.intent(identity, launch.descriptor)) {
      throw new ToolFailure("RUNTIME_STORE_FAILED",
        "无法写入执行日志（数据目录不可写或磁盘已满），已拒绝启动命令。请修复后重试。",
        "not_executed");
    }
    const startedAt = Date.now();
    const outcome = await this.exec(launch, timeoutSec, context);
    if (outcome.spawnError) {
      this.journal.settle(identity, "failed", undefined, context.changeRefs);
      throw new ToolFailure("COMMAND_FAILED", `执行失败: ${outcome.spawnError}`);
    }
    // Only an approved profile in argv form can become evidence.
    // 只有 argv 形态且命中已批准档案的执行才能成为证据。
    context.verification = this.verificationFacts(launch, outcome.exitCode, startedAt, context);
    if (outcome.aborted || outcome.timedOut) {
      this.journal.settle(identity, "cancelled", outcome.exitCode, context.changeRefs);
      throw new ToolFailure(outcome.timedOut ? "TOOL_TIMEOUT" : "CANCELLED",
        `${outcome.text}\n命令已停止`, "cancelled");
    }
    if (outcome.exitCode !== 0) {
      this.journal.settle(identity, "failed", outcome.exitCode, context.changeRefs);
      throw new ToolFailure("COMMAND_FAILED",
        `${outcome.text}\n退出码: ${outcome.exitCode ?? "?"}（命令未成功，请根据上面的输出定位原因）`);
    }
    this.journal.settle(identity, "succeeded", 0, context.changeRefs);
    return `${outcome.text}\n退出码: 0`;
  }

  // Two shapes: a structured argv (no shell involved) or a shell string. The
  // Core's decision wins; raw arguments are only a fallback for older Cores.
  // 两种形态：结构化 argv（不经 shell）或 shell 字符串。以 Core 的决定为准，
  // 原始参数只给旧版 Core 兜底。
  private launchOf(args: Record<string, unknown>, execution?: Record<string, unknown>): Launch {
    const planned = execution ?? {};
    const mode = typeof planned.mode === "string" ? planned.mode : "";
    const cwd = this.commandCwd(planned.cwd, args.cwd);
    if (mode === "argv") {
      const executable = typeof planned.executable === "string" ? planned.executable.trim() : "";
      if (!executable) {
        throw new ToolFailure("INVALID_ARGUMENT", "缺少参数 executable", "not_executed");
      }
      const rest = Array.isArray(planned.args) ? planned.args.map(String) : [];
      return argvLaunch(executable, [executable, ...rest], cwd, planned);
    }
    if (mode === "shell" && typeof planned.command === "string" && planned.command.trim()) {
      return shellLaunch(planned.command.trim(), cwd, planned);
    }
    const rawArgv = Array.isArray(args.argv) ? args.argv.map(String) : [];
    if (rawArgv.length > 0) {
      return argvLaunch(rawArgv[0], rawArgv, cwd, planned);
    }
    const command = this.stringArg(args, "command").trim();
    if (!command) {
      throw new ToolFailure("INVALID_ARGUMENT", "缺少参数 command 或 argv", "not_executed");
    }
    return shellLaunch(command, cwd, planned);
  }

  private commandCwd(planned: unknown, raw: unknown): string {
    if (typeof planned === "string" && planned.trim()) { return this.resolvePath(planned); }
    if (typeof raw === "string" && raw.trim()) { return this.resolvePath(raw); }
    return resolve(this.projectRoot);
  }

  // Facts only exist when the executable and every argument match an approved
  // profile exactly: a wrapper script must not inherit the profile's authority.
  // 只有可执行文件与全部参数都精确命中已批准档案时才产生事实：
  // 包装脚本不能继承档案的权限。
  private verificationFacts(launch: Launch, exitCode: number | null, startedAt: number,
                            context: ToolContext): Record<string, unknown> | undefined {
    if (launch.mode !== "argv" || !launch.executable) { return undefined; }
    // A process killed by a signal has no exit code to cite.
    // 被信号杀死的进程没有可引用的退出码。
    if (exitCode === null || verificationMode() === VERIFY_OFF) { return undefined; }
    const profile = matchProfile(launch.executable, launch.argv);
    if (!profile) { return undefined; }
    return {
      profileId: profile,
      executable: launch.executable,
      args: launch.argv,
      exitCode,
      startedAt,
      endedAt: Date.now(),
      // Unsaved documents mean the tree does not match what was just tested.
      // 存在未保存文档时，磁盘内容与刚刚被验证的内容不一致。
      dirty: vscode.workspace.textDocuments.some(doc => doc.isDirty),
      sessionId: context.request.sessionId ?? "",
    };
  }

  // -------------------------------------------------------------- diagnostics

  private async diagnostics(args: Record<string, unknown>): Promise<string> {
    const root = resolve(this.projectRoot);
    const filter = args.path ? this.resolvePath(args.path) : root;
    const severityArg = this.stringArg(args, "severity").toLowerCase();
    const items: DiagnosticItem[] = [];
    for (const [uri, list] of vscode.languages.getDiagnostics()) {
      if (uri.scheme !== "file") {
        continue;
      }
      const fsPath = uri.fsPath;
      if (fsPath !== root && !fsPath.startsWith(root + sep)) {
        continue;
      }
      if (fsPath !== filter && !fsPath.startsWith(filter + sep)) {
        continue;
      }
      const label = this.relativeLabel(fsPath);
      for (const diagnostic of list) {
        const severity = diagnostic.severity === vscode.DiagnosticSeverity.Error
          ? "error"
          : diagnostic.severity === vscode.DiagnosticSeverity.Warning
          ? "warning"
          : null;
        // Info / hint would drown out the real problems.
        // info / hint 不进结果，避免淡化真正的问题。
        if (!severity || (severityArg === "error" && severity !== "error")) {
          continue;
        }
        items.push({
          file: label,
          line: diagnostic.range.start.line + 1,
          column: diagnostic.range.start.character + 1,
          severity,
          message: diagnostic.message,
          source: diagnostic.source ?? "vscode",
        });
      }
    }
    items.sort((left, right) =>
      left.file === right.file ? left.line - right.line : left.file.localeCompare(right.file));
    const truncated = items.length > MAX_DIAGNOSTICS;
    const kept = truncated ? items.slice(0, MAX_DIAGNOSTICS) : items;
    return JSON.stringify({ count: kept.length, truncated, items: kept });
  }

  private exec(launch: Launch, timeoutSec: number, context: ToolContext): Promise<ExecOutcome> {
    return new Promise<ExecOutcome>((done) => {
      context.check();
      let child: ChildProcess;
      try {
        child = launch.mode === "shell" ? spawnShell(launch) : spawnArgv(launch);
      } catch (error) {
        done({ text: "", exitCode: null, timedOut: false, aborted: false,
          spawnError: messageOf(error) });
        return;
      }
      let timedOut = false;
      const stop = (): void => {
        if (!child.pid) { return; }
        if (process.platform === "win32") {
          const killer = spawn("taskkill", ["/pid", String(child.pid), "/T", "/F"], { windowsHide: true });
          killer.on("error", () => child.kill());
        } else {
          try { process.kill(-child.pid, "SIGKILL"); } catch { child.kill("SIGKILL"); }
        }
      };
      const timer = setTimeout(() => { timedOut = true; stop(); }, timeoutSec * 1000);
      context.signal.addEventListener("abort", stop, { once: true });
      let captured = "";
      let settled = false;
      const collect = (chunk: Buffer): void => {
        if (captured.length >= MAX_CAPTURE_BYTES) {
          return;
        }
        captured += chunk.toString("utf-8");
      };
      child.stdout?.on("data", collect);
      child.stderr?.on("data", collect);
      const finish = (code: number | null, spawnError?: string): void => {
        if (settled) { return; }
        settled = true;
        clearTimeout(timer);
        context.signal.removeEventListener("abort", stop);
        const body = captured.trim() === "" ? "（无输出）" : truncateOutput(captured.trim());
        done({ text: body, exitCode: code, timedOut, aborted: context.signal.aborted, spawnError });
      };
      child.on("error", (error: NodeJS.ErrnoException) => finish(null, error.message));
      child.on("close", (code) => finish(code));
    });
  }
}

// ---------------------------------------------------------------- launching

function argvLaunch(executable: string, argv: string[], cwd: string,
                    planned: Record<string, unknown>): Launch {
  return {
    mode: "argv", executable, argv, command: "", cwd,
    display: argv.join(" "),
    descriptor: descriptorOf("argv", executable, argv, cwd, planned),
  };
}

function shellLaunch(command: string, cwd: string, planned: Record<string, unknown>): Launch {
  return {
    mode: "shell", executable: "", argv: [], command, cwd,
    display: command,
    descriptor: descriptorOf("shell", "", [], cwd, planned),
  };
}

// What the journal records: what was launched, never the resolved interpreter or
// environment values (they may carry credentials).
// 日志只记启动了什么东西，不记解析后的解释器路径与环境取值（可能含凭据）。
function descriptorOf(mode: string, executable: string, argv: string[], cwd: string,
                      planned: Record<string, unknown>): Record<string, unknown> {
  const descriptor: Record<string, unknown> = {
    mode,
    executable: executable || "shell",
    args: argv,
    cwd,
  };
  for (const key of ["requestHash", "category"]) {
    if (typeof planned[key] === "string") { descriptor[key] = planned[key]; }
  }
  return descriptor;
}

// A shell line goes through the platform shell with a UTF-8 code page on Windows,
// so Chinese output stays readable.
// shell 形态经平台 shell 执行，Windows 下先切 UTF-8 代码页，中文输出才不乱码。
function spawnShell(launch: Launch): ChildProcess {
  if (process.platform === "win32") {
    return spawn("cmd.exe", ["/d", "/s", "/c", `chcp 65001>nul & ${launch.command}`],
      { cwd: launch.cwd, windowsHide: true });
  }
  return spawn("/bin/sh", ["-c", launch.command], { cwd: launch.cwd, detached: true });
}

// An argv launch does not go through a shell, with one exception: a Windows batch
// file can only be started by one. Every token is quoted, and the confirmation
// already showed the exact line that will run.
// argv 形态不经过 shell，只有一个例外：Windows 批处理文件只能由 cmd 启动。
// 每个参数都会被引号包住，而确认卡已经展示过将要执行的完整命令行。
function spawnArgv(launch: Launch): ChildProcess {
  const [executable, ...rest] = launch.argv;
  const windows = process.platform === "win32";
  if (windows && /\.(cmd|bat)$/i.test(executable)) {
    const line = [executable, ...rest].map(quoteForCmd).join(" ");
    return spawn("cmd.exe", ["/d", "/s", "/c", line], { cwd: launch.cwd, windowsHide: true });
  }
  // detached only exists to give the process its own group, so a timeout can kill
  // the whole tree; Windows uses taskkill instead.
  // detached 只是为了自成进程组，超时时能整棵树杀掉；Windows 用 taskkill 代替。
  return spawn(executable, rest, { cwd: launch.cwd, windowsHide: windows, detached: !windows });
}

// cmd cannot escape a quote inside an argument; doubling is the closest
// equivalent, and a token without special characters is left untouched.
// cmd 无法在参数内转义引号，双写是最接近的做法；不含特殊字符的参数保持原样。
function quoteForCmd(value: string): string {
  if (value === "") { return '\"\"'; }
  if (!/[\s"&|<>^%()]/.test(value)) { return value; }
  return `"${value.replace(/"/g, '""')}"`;
}

// Exact identity only: same executable base name and the same arguments in the
// same order. A prefix match would let a wrapper script borrow the profile's
// authority, and an unapproved command's exit code proves nothing.
// 只认精确身份：可执行文件基名相同、参数逐项一致。前缀匹配会让包装脚本借用档案的
// 权限，而未批准命令的退出码什么都证明不了。
function matchProfile(executable: string, argv: string[]): string | undefined {
  if (!executable || argv.length === 0) { return undefined; }
  const name = baseName(executable).toLowerCase();
  for (const profile of verificationProfiles()) {
    const id = typeof profile.profileId === "string" ? profile.profileId.trim() : "";
    const declared = typeof profile.executable === "string" ? profile.executable : "";
    if (!id || !declared) { continue; }
    if (baseName(declared).toLowerCase() !== name) { continue; }
    const expected = [baseName(declared), ...stringList(profile.args)];
    if (expected.length !== argv.length) { continue; }
    if (expected.every((item, index) => (index === 0 ? baseName(argv[0]) : argv[index]) === item)) {
      return id;
    }
  }
  return undefined;
}

function stringList(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((item): item is string => typeof item === "string") : [];
}

// Same notion of identity as the Core: last path segment, without ``.exe``.
// 与 Core 相同的身份判定：最后一段路径，去掉 ``.exe``。
function baseName(value: string): string {
  const text = (value ?? "").trim().replace(/\\/g, "/");
  const name = text.slice(text.lastIndexOf("/") + 1);
  return /\.exe$/i.test(name) && name.length > 4 ? name.slice(0, -4) : name;
}

function messageOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

// Compact long output: keep the head (command echo) and the tail (failure).
// 长输出压缩：保留头部（命令回显）与尾部（失败信息）。
function truncateOutput(text: string): string {
  if (text.length <= MAX_OUTPUT_CHARS) {
    return text;
  }
  const tailChars = MAX_OUTPUT_CHARS - HEAD_OUTPUT_CHARS;
  const head = text.slice(0, HEAD_OUTPUT_CHARS);
  const tail = text.slice(text.length - tailChars);
  const omitted = text.slice(HEAD_OUTPUT_CHARS, text.length - tailChars).split(/\r?\n/).length;
  const total = text.split(/\r?\n/).length;
  return `${head}\n...（中间省略 ${omitted} 行，共 ${total} 行）...\n${tail}`;
}
