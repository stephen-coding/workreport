// Core process lifecycle, settings push and notification routing.
// Core 进程生命周期、设置下发与通知路由。

import { createHash, randomUUID } from "crypto";
import { homedir } from "os";
import { join } from "path";
import * as vscode from "vscode";
import { locateCoreExe, locateCoreHome, locatePython } from "./locator";
import { ArtifactEntry, AskAnswer, AskQuestion, ChatPanel, HistoryEntry, PendingMemory, TeamEntry, TodoItem } from "./panel";
import { RpcConnection, RpcMessage } from "./rpc";
import { AFTER_APPLY, BEFORE_APPLY, collectSettings, editReviewMode } from "./settings";
import { ensureApiKey } from "./secrets";
import { ToolRunner } from "./tools";
import { ChangeSync, hasPendingChanges } from "./changes/sync";
import { REVIEW_CAPABILITY, ReviewSummary } from "./changes/summary";
import { ExecutionJournal } from "./executionJournal";
import { TRUST_CAPABILITY, WorkspaceTrustState, offerTrust } from "./trust";
import { WorkspaceMonitor } from "./workspaceMonitor";
import { showDiff } from "./diff";
import { t } from "./strings";
import { deliveryCard, deliveryEvidence, deliveryPresent } from "./ui/deliveryFacts";

// Execution results may carry facts the Core can record as evidence.
// 执行结果可以带上 Core 能记为证据的事实。
const VERIFICATION_CAPABILITY = "verification-evidence-v1";

export class CoreSession {
  private connection?: RpcConnection;
  private currentTaskId: string | null = null;
  private sendState: "idle" | "starting" | "running" | "stopping" = "idle";
  private startingCore?: Promise<void>;
  private earlyEvents: RpcMessage[] = [];
  private readonly pendingConfirms = new Map<string, RpcConnection>();
  // Question cards waiting for an answer; a stop must withdraw them instead of leaving them stale.
  // 等待回答的提问卡；停止时必须收起，不能留一张无效的卡。
  private readonly pendingAsks = new Set<string>();
  private sendEpoch = 0;
  private coreEpoch = 0;
  private disposed = false;
  private readonly projectRoot: string;
  private readonly projectId: string;
  private readonly dataDir: string;
  private readonly toolRunner: ToolRunner;
  // Host authority: VS Code's workspace trust, with a monotonic epoch.
  // 宿主权威：VS Code 的工作区信任，带递推 epoch。
  private readonly trust: WorkspaceTrustState;
  // Durable command attempts; reconciled with the Core after every hello.
  // 持久的命令尝试记录；每次握手后与 Core 核对。
  private readonly journal: ExecutionJournal;
  private monitor?: WorkspaceMonitor;
  private readonly trustWatch: vscode.Disposable[];
  private readonly reviewSyncs = new WeakMap<RpcConnection, ChangeSync>();
  // Last summary shown in the strip; review actions reuse its revision and change set.
  // 变更区当前展示的摘要；审阅动作用它的 revision 与变更集合。
  private summary?: ReviewSummary;
  // The finish payload of the current turn; the delivery card is rebuilt from it whenever the
  // ledger lands, so the review dimension follows Keep/Undo without a second finish event.
  // 当前轮的结束事实；账本晚到时用它重建交付卡，审阅维度随 Keep/Undo 就地更新。
  private lastFinish?: Record<string, unknown>;
  private deliveryShown = false;
  private reviewPending = false;
  private toolsCapable = false;
  private stepSeq = 0;
  // Label and start time per running invocation: progress and end reuse the same first line,
  // because chat/toolEnd only carries the tool name, not its arguments.
  // 正在跑的调用：首行文案与起始时间；结束事件只带工具名，因此沿用开始时的标签。
  private readonly toolTraces = new Map<string, { label: string; startedAt: number }>();
  // Read from SecretStorage / env once, then reused for every settings push.
  // 启动时从加密存储 / 环境变量读一次，之后每次下发复用。
  private apiKey = "";
  private readonly keyReady: Promise<void>;
  // Conversation currently shown; new tabs (and old files) keep their own id.
  // 当前显示的会话 id；新建会话或重开历史时会更换。
  private sessionId: string;

  constructor(private readonly context: vscode.ExtensionContext,
              private readonly panel: ChatPanel) {
    this.projectRoot = vscode.workspace.workspaceFolders?.[0]?.uri.fsPath ?? process.cwd();
    this.projectId = createHash("sha1").update(this.projectRoot).digest("hex").slice(0, 12);
    this.sessionId = this.projectId;
    this.dataDir = join(homedir(), ".agent", "data", this.projectId);
    this.trust = new WorkspaceTrustState(context);
    this.journal = new ExecutionJournal(this.dataDir);
    this.toolRunner = new ToolRunner(this.projectRoot, this.dataDir);
    this.toolRunner.setReviewSync((id, connection) => this.refreshReview(connection, id));
    // A trust grant or a different folder changes the authority scope; the Core
    // must hear about it immediately, not on the next restart.
    // 信任授予或工作区目录变化都会改变授权范围，Core 必须立即知道，而不是等下次重启。
    this.trustWatch = [
      vscode.workspace.onDidGrantWorkspaceTrust(() => this.pushTrust()),
      vscode.workspace.onDidChangeWorkspaceFolders(() => this.pushTrust()),
    ];
    this.keyReady = this.loadApiKey();
    this.panel.setHandlers({
      onSend: (text) => void this.send(text),
      onStop: () => this.stop(),
      onConfirm: (id, approved) => this.replyConfirm(id, approved),
      onHistoryList: () => void this.loadHistory(),
      onHistoryOpen: (id) => void this.openSession(id),
      onHistoryDelete: (id) => void this.deleteSession(id),
      onHistorySearch: (query) => void this.searchHistory(query),
      onMemoryList: () => void this.loadMemories(),
      onMemoryResolve: (id, approve, content) => void this.resolveMemory(id, approve, content),
      onNewSession: () => this.newSession(),
      onTeamList: () => void this.loadTeams(),
      onTeamSelect: (name) => void this.setTeam(name),
      onArtifacts: () => void this.loadArtifacts(),
      onReview: (action, changeId) => void this.reviewChange(action, changeId),
      onChangeDiff: (changeId) => void this.diffChange(changeId),
      onChangeOpen: (changeId) => void this.openChange(changeId),
      onEditMode: (afterApply) => void this.setEditMode(afterApply),
      onReady: () => void this.replayState(),
      onAsk: (askId, answers, skipped) => this.answerAsk(askId, answers, skipped),
    });
    this.panel.setEditMode(editReviewMode() === AFTER_APPLY);
    this.toolRunner.setEditReview(editReviewMode() === AFTER_APPLY, false);
  }

  // Migrate a plaintext key on first start; a broken SecretStorage must never
  // block the chat, so failures fall back to the environment variable.
  // 首次启动迁移明文 Key；加密存储不可用时退回环境变量，不阻断对话。
  private async loadApiKey(): Promise<void> {
    try {
      const { key, migrated } = await ensureApiKey(this.context);
      this.apiKey = key;
      if (migrated) {
        this.panel.setStatus(t("status.keyMigrated"));
      }
    } catch (error) {
      this.apiKey = (process.env.OPENAI_API_KEY ?? "").trim();
      const message = error instanceof Error ? error.message : String(error);
      this.panel.appendSystem(t("sys.hint", t("msg.keyFallback", message)));
    }
  }

  async ensureStarted(): Promise<void> {
    if (!this.startingCore) {
      this.startingCore = this.startCore().finally(() => { this.startingCore = undefined; });
    }
    await this.startingCore;
  }

  private async startCore(): Promise<void> {
    if (this.connection?.isAlive()) {
      return;
    }
    const epoch = this.coreEpoch;
    await this.keyReady;
    if (this.disposed || epoch !== this.coreEpoch) { return; }
    const executable = locateCoreExe(this.context);
    const python = locatePython();
    const coreHome = locateCoreHome(this.context);
    if (!executable && !coreHome) {
      throw new Error("未找到 core 目录或打包好的 Core。请设置 agentCoder.coreHome 或 AGENT_CORE_HOME");
    }
    if (!executable && !python) {
      throw new Error("未找到 Python（需 3.9+）。请设置 agentCoder.pythonPath 或 AGENT_PYTHON");
    }
    const dataDir = this.dataDir;
    const connection = new RpcConnection({
      executable,
      python,
      coreHome,
      projectId: this.projectId,
      dataDir,
    });
    connection.on("notification", (message: RpcMessage) => {
      if (this.connection === connection) { this.onNotification(message); }
    });
    connection.on("stderr", (chunk: string) => {
      if (chunk.toLowerCase().includes("traceback")) {
        this.panel.appendSystem(chunk.trim().slice(0, 400));
      }
    });
    connection.on("exit", (code: number | null, reason?: Error) => {
      this.toolRunner.disconnect(connection);
      if (this.connection !== connection || this.disposed) { return; }
      this.sendEpoch++;
      this.withdrawConfirms();
      this.currentTaskId = null;
      this.sendState = "idle";
      this.earlyEvents = [];
      this.panel.setBusy(false);
      this.pushLedgerGate();
      this.panel.setStatus(t("status.coreExited", code ?? "?"));
      this.panel.appendSystem(t("sys.notice",
        t("msg.coreExited", reason?.message ?? t("msg.coreExitedDefault"))));
    });
    this.connection = connection;
    // ``team`` promises the Core that this shell can render the pre-review card;
    // without it the Core falls back to one confirmation per write.
    // team 表示本 Shell 能渲染预审卡；不声明时 Core 会退化成逐次确认。
    connection.notify("ide/hello", {
      protocolVersion: "1.0",
      ide: "vscode",
      // ``ask-user`` promises a renderable question card; without it the Core skips ask_user
      // instead of waiting for an answer that cannot arrive.
      // ask-user 表示本 Shell 能渲染提问卡；不声明时 Core 直接跳过提问而不等超时。
      capabilities: ["team", "tool-lifecycle-v2", REVIEW_CAPABILITY, "ask-user",
        TRUST_CAPABILITY, VERIFICATION_CAPABILITY],
    });
    // Trust before any work: the Core refuses to start a task in a restricted workspace.
    // 先交信任结论再开工：受限工作区里 Core 拒绝启动任务。
    connection.notify("workspace/trust", this.trust.payload());
    connection.notify("settings/update", collectSettings(this.apiKey));
    // One watcher per process: it forwards change hints, never content.
    // 每个进程一个监听器：只转发变更提示，不传内容。
    this.monitor?.dispose();
    this.monitor = new WorkspaceMonitor(this.projectRoot,
      (method, params) => { if (this.connection === connection) { connection.notify(method, params); } },
      () => this.trust.isTrusted);
    this.panel.setStatus(t("status.starting"));
  }

  async send(text: string): Promise<void> {
    if (this.disposed || !text.trim() || this.sendState !== "idle") {
      return;
    }
    const epoch = ++this.sendEpoch;
    this.sendState = "starting";
    this.lastFinish = undefined;
    this.deliveryShown = false;
    this.earlyEvents = [];
    this.panel.setBusy(true);
    this.pushLedgerGate();
    try {
      await this.ensureStarted();
    } catch (error) {
      if (epoch !== this.sendEpoch || this.disposed) { return; }
      this.panel.appendSystem(t("sys.error", error instanceof Error ? error.message : String(error)));
      this.panel.restoreDraft(text);
      this.sendState = "idle";
      this.panel.setBusy(false);
      this.pushLedgerGate();
      return;
    }
    if (epoch !== this.sendEpoch || this.disposed) { return; }
    const connection = this.connection;
    if (!connection || this.isStopping()) {
      this.panel.restoreDraft(text);
      this.sendState = "idle";
      this.panel.setBusy(false);
      this.pushLedgerGate();
      return;
    }
    this.panel.appendUser(text);
    this.panel.setBusy(true);
    this.panel.setStatus(t("status.thinking"));
    try {
      const summary = await this.syncReview(connection, this.sessionId);
      if (epoch !== this.sendEpoch || this.disposed) { return; }
      if (this.isStopping()) { this.sendState = "idle"; this.panel.setBusy(false); this.pushLedgerGate(); this.panel.setStatus(t("status.stopped")); return; }
      // Starting a turn closes the ledger for actions until it finishes.
      // 开跑后账本动作关闭，直到本轮结束。
      this.summary = summary;
      this.panel.setChanges(summary, false, this.ledgerLock());
      const response = await connection.request("chat/start", {
        sessionId: this.sessionId,
        reviewRevision: summary.revision,
        message: text,
        contextSnapshot: this.snapshot(),
      });
      const taskId = response.result?.taskId;
      if (this.connection !== connection || epoch !== this.sendEpoch || this.disposed) {
        if (typeof taskId === "string") {
          this.toolRunner.cancel(connection, taskId);
          if (connection.isAlive()) { connection.notify("chat/cancel", { taskId }); }
        }
        return;
      }
      if (typeof taskId !== "string") { throw new Error("Core 未返回 taskId"); }
      this.currentTaskId = taskId;
      if (this.isStopping()) { this.stop(); }
      else { this.sendState = "running"; this.pushLedgerGate(); }
      const events = this.earlyEvents;
      this.earlyEvents = [];
      for (const event of events) { this.onNotification(event); }
    } catch (error) {
      if (epoch !== this.sendEpoch || this.disposed) { return; }
      this.panel.appendSystem(t("sys.error", error instanceof Error ? error.message : String(error)));
      // ``chat/start`` never produced a task, so the message was never delivered: hand it back.
      // ``chat/start`` 没开出任务，这段消息根本没送达，交回输入框。
      this.panel.restoreDraft(text);
      this.sendState = "idle";
      this.earlyEvents = [];
      this.panel.finishMessage();
      this.panel.setBusy(false);
      this.pushLedgerGate();
      this.panel.setStatus(t("status.error"));
    }
  }

  private async syncReview(connection: RpcConnection, id: string): Promise<ReviewSummary> {
    const hello = await connection.coreHello();
    const alive = (): boolean => !this.disposed && this.connection === connection && connection.isAlive();
    if (!alive()) { throw new Error("摘要所属连接已失效，请重试。"); }
    if (!Array.isArray(hello.capabilities) || !hello.capabilities.includes(REVIEW_CAPABILITY)) {
      const summary = await this.toolRunner.reviewSummary(id);
      if (!alive()) { throw new Error("摘要所属连接已失效，请重试。"); }
      return summary;
    }
    let sync = this.reviewSyncs.get(connection);
    if (!sync) {
      sync = new ChangeSync(session => this.toolRunner.reviewSummary(session),
        page => connection.request("changes/snapshot", { ...page }, 10000), alive);
      this.reviewSyncs.set(connection, sync);
    }
    return sync.sync(id);
  }

  private async refreshReview(connection: RpcConnection, id: string): Promise<void> {
    try {
      const summary = await this.syncReview(connection, id);
      // A summary for another (e.g. being deleted) session must not repaint this strip.
      // 其他会话（例如正在删除的历史）的摘要不能刷到这个会话的面板上。
      if (id === this.sessionId && this.connection === connection && connection.isAlive() && !this.disposed) {
        this.summary = summary;
        this.panel.setChanges(summary, this.canReview(), this.ledgerLock());
        this.refreshDelivery();
      }
    } catch (error) {
      if (this.connection === connection && connection.isAlive() && !this.disposed) {
        this.panel.appendSystem(t("sys.reviewFailed", describe(error)));
      }
    }
  }

  // One rule, three answers: actionable, or the reason the strip states.
  // Ledger actions wait while the turn runs, while a stop is unconfirmed and while an earlier
  // decision is still on its way; Diff and Open only read the ledger and stay available.
  // 一条规则：可用，或给出变更条上写明的原因。
  // 执行中、停止未确认、上一个决定未返回时账本动作关闭；Diff 与打开只读账本，始终可用。
  private ledgerLockKey(): string {
    if (this.reviewPending) { return "changes.locked.deciding"; }
    if (this.sendState === "starting") { return "changes.locked.starting"; }
    if (this.sendState === "running") { return "changes.locked.running"; }
    if (this.sendState === "stopping") { return "changes.locked.stopping"; }
    if (this.toolRunner.hasPending(this.sessionId)) { return "changes.locked.pending"; }
    return "";
  }

  private canReview(): boolean {
    return this.ledgerLockKey() === "";
  }

  private ledgerLock(): string {
    const key = this.ledgerLockKey();
    return key ? t(key) : "";
  }

  // Restate the gate on every state change so the strip never shows a dead button without a
  // reason; rows come from the host cache, nothing is re-read from disk.
  // 每次状态变化都重述门限，变更条不会出现没有原因的死按钮；行数据来自宿主缓存，不重新读盘。
  private pushLedgerGate(): void {
    this.panel.setChangeGate(this.canReview(), this.ledgerLock());
  }

  // Re-read the ledger even without a Core: the local snapshot is the source of truth.
  // 即使 Core 未启动也读本地账本：本地快照才是事实来源。
  private async refreshChanges(): Promise<void> {
    try {
      const connection = this.connection?.isAlive() ? this.connection : undefined;
      const summary = connection
        ? await this.syncReview(connection, this.sessionId)
        : await this.toolRunner.reviewSummary(this.sessionId);
      if (this.disposed) { return; }
      this.summary = summary;
      this.panel.setChanges(summary, this.canReview(), this.ledgerLock());
      this.refreshDelivery();
    } catch (error) {
      if (!this.disposed) {
        this.panel.appendSystem(t("sys.reviewFailedRetry", describe(error)));
      }
    }
  }

  // The webview was rebuilt: repaint mode, busy state and the ledger from the host.
  // 视图重建后：模式、忙态与账本都由宿主重新画一遍。
  private async replayState(): Promise<void> {
    this.panel.setEditMode(editReviewMode() === AFTER_APPLY);
    this.panel.setBusy(this.sendState !== "idle");
    await this.refreshChanges();
  }

  // ------------------------------------------------------------ delivery card

  // A finished turn is described by three independent facts. The card is mounted once and then
  // repainted in place: the ledger often lands a moment later, and a second card would read as a
  // second turn.
  // 一轮结束由三个独立事实描述。卡片只挂一次，之后就地重绘：账本常晚到一步，叠张新卡会被读成两轮。
  private showDelivery(finish: Record<string, unknown>, unsettled: number): void {
    if (!deliveryPresent(finish)) {
      // No outcome and no handoff means the turn cannot claim anything, least of all success.
      // 既无终态也无交接卡：这一轮不能声称任何结论，更不是成功。
      this.lastFinish = undefined;
      this.panel.appendSystem("\n  " + t("delivery.exec.missing"));
      // Unaccounted calls stay the more actionable fact when both are true.
      // 两者同时成立时，未收尾的调用是更需要处置的事实。
      if (unsettled > 0) {
        this.panel.setStatus(t("status.turnEndedUnknown", unsettled));
        this.panel.appendSystem("\n  " + t("msg.unsettledCalls", unsettled));
      } else {
        this.panel.setStatus(t("delivery.exec.missing"));
      }
      return;
    }
    this.lastFinish = finish;
    this.refreshDelivery();
    this.panel.setStatus(unsettled > 0
      ? t("status.turnEndedUnknown", unsettled)
      : t("status.ready"));
    if (unsettled > 0) {
      this.panel.appendSystem("\n  " + t("msg.unsettledCalls", unsettled));
    }
  }

  private refreshDelivery(): void {
    if (!this.lastFinish) { return; }
    const statuses = this.summary ? this.summary.changes.map(change => change.status) : null;
    const card = deliveryCard(this.lastFinish, statuses);
    const evidence = deliveryEvidence(this.lastFinish);
    if (this.deliveryShown) {
      this.panel.updateDelivery(card, evidence);
    } else {
      this.deliveryShown = true;
      this.panel.showDelivery(card, evidence);
    }
  }

  // Newest open change set: a batch action targets it, a single file targets its own.
  // 最新的未关闭变更集：批量动作针对它，单文件动作针对文件所在的集合。
  private newestSet(summary: ReviewSummary): { id: string; revision: number } | undefined {
    const open = summary.changeSets.filter(set => !set.closed);
    return open.length ? open[open.length - 1] : undefined;
  }

  private async reviewChange(action: "keep" | "undo" | "keep_current", changeId?: string): Promise<void> {
    if (!this.canReview()) {
      this.panel.setStatus(this.ledgerLock() || t("status.busyLedger"));
      return;
    }
    const summary = this.summary;
    if (!summary) {
      this.panel.appendSystem(t("sys.hint", t("msg.noChanges")));
      return;
    }
    const change = changeId ? summary.changes.find(item => item.id === changeId) : undefined;
    if (changeId && !change) {
      this.panel.appendSystem(t("sys.error", t("msg.changeMissing")));
      return;
    }
    const set = change
      ? summary.changeSets.find(item => item.id === change.changeSetId && !item.closed)
      : this.newestSet(summary);
    if (!set) {
      this.panel.appendSystem(t("sys.hint", t("msg.noPendingChanges")));
      return;
    }
    // keep_current ends the tracking: the current bytes become the accepted state.
    // keep_current 结束跟踪：当前字节即用户认可的内容。
    const confirmCurrent = async (path: string): Promise<boolean> => {
      const answer = await vscode.window.showWarningMessage(
        t("changes.keepCurrent.message", path), { modal: true }, t("changes.keepCurrent.confirm"));
      return answer === t("changes.keepCurrent.confirm");
    };
    this.reviewPending = true;
    this.panel.setChangeBusy(true);
    this.pushLedgerGate();
    try {
      const result = await this.toolRunner.reviewChanges({
        actionId: randomUUID(), sessionId: this.sessionId, changeSetId: set.id,
        revision: set.revision, action, changeId,
      }, id => id === this.sessionId && this.sendState !== "idle", confirmCurrent);
      const label = action === "keep" ? t("changes.keep")
        : action === "undo" ? t("changes.undo") : t("changes.release");
      this.panel.appendSystem("\n  " + t("sys.change", t("msg.reviewResult",
        label, result.succeeded, result.conflicts, result.failed)));
      for (const item of result.items.filter(entry => entry.state !== "succeeded")) {
        this.panel.appendSystem("  " + t("sys.change", t("msg.reviewItem",
          item.changeId.slice(0, 8), item.state)
          + (item.errorCode ? ` ${item.errorCode}` : "")));
      }
      this.panel.setStatus(result.conflicts || result.failed ? t("status.changesPartial") : t("status.changesDone"));
    } catch (error) {
      this.panel.appendSystem(t("sys.error", t("msg.changeActionFailed", describe(error))));
    } finally {
      this.reviewPending = false;
      this.panel.setChangeBusy(false);
      await this.refreshChanges();
    }
  }

  // Left side is the recorded snapshot; the right side is the current file when it is uncertain.
  // 左侧是记账快照；状态不确定时右侧换成当前文件。
  private async diffChange(changeId: string): Promise<void> {
    if (!changeId) { return; }
    try {
      const diff = await this.toolRunner.changeDiff(this.sessionId, changeId);
      await showDiff(diff.path, t("diff.snapshot"), diff.before,
        diff.current !== undefined ? t("diff.current") : t("diff.after"), diff.current ?? diff.after);
    } catch (error) {
      this.panel.appendSystem(t("sys.error", t("msg.diffOpenFailed", describe(error))));
    }
  }

  private async openChange(changeId: string): Promise<void> {
    const change = this.summary?.changes.find(item => item.id === changeId);
    if (!change) {
      this.panel.appendSystem(t("sys.error", t("msg.fileRecordMissing")));
      return;
    }
    try {
      await vscode.window.showTextDocument(vscode.Uri.file(join(this.projectRoot, change.path)), { preview: true });
    } catch (error) {
      this.panel.appendSystem(t("sys.error", t("msg.fileOpenFailed", describe(error))));
    }
  }

  private async setEditMode(afterApply: boolean): Promise<void> {
    try {
      await vscode.workspace.getConfiguration("agentCoder")
        .update("editReviewMode", afterApply ? AFTER_APPLY : BEFORE_APPLY, vscode.ConfigurationTarget.Global);
    } catch (error) {
      this.panel.appendSystem(t("sys.error", t("msg.saveEditModeFailed", describe(error))));
      this.panel.setEditMode(editReviewMode() === AFTER_APPLY);
      return;
    }
    this.toolRunner.setEditReview(afterApply, this.toolsCapable);
    this.panel.setEditMode(afterApply);
    this.panel.setStatus(afterApply && !this.toolsCapable
      ? t("status.editModeCompat")
      : afterApply
        ? t("status.editModeAfter")
        : t("status.editModeBefore"));
    this.pushSettings();
  }

  // Settings-page changes must reach the write gate too, not only the in-panel toggle.
  // 设置页里改编辑模式也要更新写入门控，而不只是面板上的按钮。
  refreshEditMode(): void {
    const afterApply = editReviewMode() === AFTER_APPLY;
    this.toolRunner.setEditReview(afterApply, this.toolsCapable);
    // Without the ledger capability after_apply never takes effect; show what actually runs.
    // 没有账本能力时 after_apply 不生效，面板如实显示实际行为。
    this.panel.setEditMode(this.toolsCapable ? afterApply : false);
  }

  private isStopping(): boolean { return this.sendState === "stopping"; }

  stop(): void {
    if (this.sendState === "idle") { return; }
    this.sendState = "stopping";
    this.pushLedgerGate();
    this.withdrawConfirms();
    // A card whose turn is being stopped must not stay clickable: answer skip at once.
    // 正在停止的一轮，提问卡不能再可点：立即回一个跳过。
    this.withdrawAsks(true);
    this.panel.setStatus(t("status.stopping"));
    if (this.connection && this.currentTaskId) {
      this.toolRunner.cancel(this.connection, this.currentTaskId);
      this.connection.notify("chat/cancel", { taskId: this.currentTaskId });
    }
  }

  pushSettings(): void {
    void this.keyReady.then(() => {
      this.connection?.notify("settings/update", collectSettings(this.apiKey));
    });
  }

  // Live connection for callers that only read (inline completion); undefined
  // while the Core is down keeps typing free of prompts.
  // 供只读调用方（行内补全）使用的连接；Core 未就绪时返回 undefined，输入不受影响。
  connectionOrNull(): RpcConnection | undefined {
    return this.connection?.isAlive() ? this.connection : undefined;
  }

  // --------------------------------------------------------------- history

  // List stored conversations; starts the Core first when it is not running yet.
  // 历史列表：Core 未启动时先启动，再取列表。
  private async loadHistory(): Promise<void> {
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      const response = await connection.request("session/list", {});
      this.panel.showHistory(toEntries(response.result?.sessions));
    } catch (error) {
      this.panel.appendSystem(t("sys.error", t("msg.historyLoadFailed", describe(error))));
    }
  }

  // Replay one stored conversation and keep talking to it from now on.
  // 重放一条历史会话，并把后续对话接到这条会话上。
  private async openSession(id: string): Promise<void> {
    if (!id) {
      return;
    }
    if (this.sendState !== "idle") {
      this.panel.appendSystem("\n  " + t("sys.hint", t("msg.busySwitch")));
      return;
    }
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      await this.syncReview(connection, id);
      if (this.sendState !== "idle" || this.connection !== connection || this.disposed) { return; }
      const response = await connection.request("session/get", { sessionId: id });
      const result = response.result ?? {};
      if (this.sendState !== "idle" || this.connection !== connection || this.disposed) { return; }
      this.sessionId = id;
      // The old strip belongs to the previous conversation until the refresh lands.
      // 刷新完成前，旧变更条属于上一个会话，先清掉。
      this.summary = undefined;
      this.lastFinish = undefined;
      this.deliveryShown = false;
      this.panel.reset();
      for (const item of asArray(result.messages)) {
        const text = String(item.content ?? "");
        if (text.trim()) {
          this.panel.appendHistory(String(item.role ?? ""), text);
        }
      }
      this.panel.setTodos(toTodos(result.todos));
      this.panel.appendSystem("\n  " + t("msg.historyLoaded"));
      this.panel.setStatus(t("status.ready"));
      // The reopened conversation may still own pending writes.
      // 重开的会话可能还有待处理写入。
      await this.refreshChanges();
    } catch (error) {
      this.panel.appendSystem(t("sys.error", t("msg.historyOpenFailed", describe(error))));
    }
  }

  private newSession(): void {
    if (this.sendState !== "idle") {
      this.panel.appendSystem("\n  " + t("sys.hint", t("msg.busyNew")));
      return;
    }
    // The timestamp keeps a new conversation from overwriting an old file.
    // 带时间戳的新 id，避免新建会话覆盖已有历史。
    this.sessionId = `${this.projectId}#${Date.now().toString(36)}`;
    this.summary = undefined;
    this.lastFinish = undefined;
    this.deliveryShown = false;
    this.panel.reset();
    this.panel.setStatus(t("status.newSession"));
  }

  private async deleteSession(id: string): Promise<void> {
    if (!id) {
      return;
    }
    const answer = await vscode.window.showWarningMessage(
      t("history.delete.message"), { modal: true }, t("history.delete.confirm"));
    if (answer !== t("history.delete.confirm")) {
      return;
    }
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      const busy = (): boolean => (id === this.sessionId && this.sendState !== "idle") || this.toolRunner.hasPending(id);
      if (busy()) { throw new Error(t("msg.busyDelete")); }
      const summary = await this.syncReview(connection, id);
      if (busy()) { throw new Error(t("msg.busyDelete")); }
      if (hasPendingChanges(summary)) { throw new Error(t("msg.pendingDelete")); }
      const response = await connection.request("session/delete", { sessionId: id });
      const freed = Number(response.result?.freedBytes ?? 0);
      if (id === this.sessionId) {
        this.newSession();
      }
      // Say how much disk the delete actually reclaimed.
      // 告诉用户这次删除真正释放了多少磁盘。
      this.panel.setStatus(t("status.historyDeleted")
        + (freed > 0 ? t("status.historyFreed", formatSize(freed)) : ""));
      await this.loadHistory();
    } catch (error) {
      this.panel.appendSystem(t("sys.error", t("msg.historyDeleteFailed", describe(error))));
    }
  }

  // Empty query falls back to the plain list so clearing the box restores it.
  // 查询为空时退回完整列表：清空搜索框就能恢复。
  private async searchHistory(query: string): Promise<void> {
    if (!query.trim()) {
      await this.loadHistory();
      return;
    }
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      const response = await connection.request("session/search", { query, limit: 20 });
      this.panel.showHistorySearch(toSearchEntries(response.result?.results), query);
    } catch (error) {
      this.panel.appendSystem(`[错误] 搜索历史失败：${describe(error)}`);
    }
  }

  // ---------------------------------------------------------------- memory

  private async loadMemories(): Promise<void> {
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      const response = await connection.request("memory/pending", {});
      this.panel.showMemories(toMemories(response.result?.items));
    } catch (error) {
      this.panel.appendSystem(`[错误] 读取记忆候选失败：${describe(error)}`);
    }
  }

  // Re-read after every decision so the list matches the Core.
  // 每次处理完重新拉一次，保证列表与 Core 一致。
  private async resolveMemory(id: string, approve: boolean, content?: string): Promise<void> {
    if (!id) {
      return;
    }
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      if (approve) {
        const params: Record<string, unknown> = { id };
        if (content) {
          params.content = content;
        }
        const response = await connection.request("memory/promote", params);
        const result = response.result ?? {};
        const duplicate = result.duplicate as Record<string, unknown> | undefined;
        this.panel.setStatus(t("status.memoryRemembered", String(result.title ?? ""))
          + (duplicate ? t("status.memorySimilar", String(duplicate.id)) : ""));
      } else {
        await connection.request("memory/discard", { id });
        this.panel.setStatus(t("status.memoryIgnored"));
      }
      await this.loadMemories();
    } catch (error) {
      this.panel.appendSystem(`[错误] 记忆操作失败：${describe(error)}`);
    }
  }

  // ------------------------------------------------------------------ team

  // Roster for the toolbar selector. The Core owns the list; until it answers
  // the selector only shows 「不启用」, which is also the shipped default.
  // 名册由 Core 维护；未答复前下拉只有「不启用」，这也是发布的默认值。
  private async loadTeams(): Promise<void> {
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      const response = await connection.request("team/list", {});
      const teams = toTeams(response.result?.teams);
      const active = teams.find((team) => team.active)?.name ?? "";
      this.panel.setTeams(teams, active);
    } catch (error) {
      this.panel.appendSystem(`[错误] 读取团队名簿失败：${describe(error)}`);
    }
  }

  // Switching teams is a user knob, so it is persisted and pushed like the model.
  // 团队开关属于用户配置：与模型选择一样持久化并下发。
  private async setTeam(name: string): Promise<void> {
    const target = name.trim();
    try {
      await vscode.workspace.getConfiguration("agentCoder")
        .update("activeTeam", target, vscode.ConfigurationTarget.Workspace);
    } catch (error) {
      this.panel.appendSystem(`[错误] 保存团队设置失败：${describe(error)}`);
      return;
    }
    this.pushSettings();
    this.panel.setStatus(target ? t("status.teamOn", target) : t("status.teamOff"));
    this.panel.appendSystem(target
      ? `\n  [团队] 已启用「${target}」：成员按 capability 授权，实现阶段先给一次预审。`
      : "\n  [团队] 已停用：回到单人逐次确认。");
    await this.loadTeams();
  }

  // Blackboard drawer: every artifact of this conversation, newest last.
  // 黑板抽屉：本会话的全部交付物。
  private async loadArtifacts(): Promise<void> {
    const connection = await this.connected();
    if (!connection) {
      return;
    }
    try {
      const response = await connection.request("team/artifacts", { sessionId: this.sessionId });
      this.panel.showArtifacts(toArtifacts(response.result?.artifacts));
    } catch (error) {
      this.panel.appendSystem(`[错误] 读取交付物失败：${describe(error)}`);
    }
  }

  // Shared "start if needed, then hand over the connection" step.
  // 历史操作共用：必要时启动 Core，再把连接交给调用方。
  private async connected(): Promise<RpcConnection | undefined> {
    try {
      await this.ensureStarted();
    } catch (error) {
      this.panel.appendSystem(`[错误] ${describe(error)}`);
      return undefined;
    }
    return this.connection;
  }

  async restart(): Promise<void> {
    this.coreEpoch++;
    this.sendEpoch++;
    this.withdrawConfirms();
    this.withdrawAsks(false);
    if (this.connection) {
      this.toolRunner.disconnect(this.connection);
      this.connection.dispose();
    }
    this.connection = undefined;
    this.sendState = "idle";
    this.earlyEvents = [];
    this.currentTaskId = null;
    this.panel.setBusy(false);
    await this.startingCore?.catch(() => undefined);
    if (!this.disposed) { await this.ensureStarted(); }
  }

  dispose(): void {
    this.disposed = true;
    for (const watch of this.trustWatch) { watch.dispose(); }
    this.monitor?.dispose();
    this.monitor = undefined;
    this.toolRunner.dispose();
    this.coreEpoch++;
    this.sendEpoch++;
    this.withdrawConfirms();
    this.withdrawAsks(false);
    if (this.connection) {
      this.toolRunner.disconnect(this.connection);
      this.connection.dispose();
    }
    this.connection = undefined;
    this.sendState = "idle";
    this.earlyEvents = [];
  }

  // ------------------------------------------------------------- trust/runtime

  // Re-publish the host's trust answer; the epoch makes an old frame useless.
  // 重新发布宿主的信任结论；epoch 让旧帧失效。
  private pushTrust(): void {
    const connection = this.connection;
    if (!connection || !connection.isAlive()) { return; }
    try {
      connection.notify("workspace/trust", this.trust.payload());
    } catch {
      // The connection died between the check and the write; the next hello resends.
      // 检查与写入之间连接可能断掉，下次握手会重发。
    }
  }

  // Report every durable command attempt in pages of the contract's size. The
  // Core merges them with its own intents: a terminal record is imported, a bare
  // intent stays unknown, and nothing is ever replayed.
  // 按契约的页大小上报所有持久命令尝试；Core 与之合并：有终态就导入，
  // 只有意图则保持未知，任何情况都不重放。
  private reconcileRuntime(): void {
    const connection = this.connection;
    if (!connection || !connection.isAlive()) { return; }
    let entries;
    try {
      entries = this.journal.recent(0);
    } catch {
      return;
    }
    const snapshotId = randomUUID();
    const pageSize = 100;
    const pages = Math.max(1, Math.ceil(entries.length / pageSize));
    for (let page = 0; page < pages; page++) {
      const share = entries.slice(page * pageSize, page * pageSize + pageSize).map((entry) => {
        const item: Record<string, unknown> = {
          invocationId: entry.invocationId,
          taskId: entry.taskId,
          state: entry.state,
        };
        if (typeof entry.exitCode === "number") { item.exitCode = entry.exitCode; }
        if (entry.changeRefs.length > 0) { item.changeRefs = entry.changeRefs; }
        return item;
      });
      void connection.request("runtime/reconcile",
        { snapshotId, page, pages, complete: true, entries: share }).catch(() => undefined);
    }
  }

  // ----------------------------------------------------------- notifications

  private onNotification(message: RpcMessage): void {
    const params = message.params ?? {};
    if (message.method === "agent/confirmWithdraw") {
      const id = String(params.confirmId ?? "");
      this.pendingConfirms.delete(id);
      this.panel.withdrawConfirm(id);
      return;
    }
    if (message.method === "ask/withdraw") {
      const id = String(params.askId ?? "");
      this.pendingAsks.delete(id);
      this.panel.withdrawAsk(id);
      return;
    }
    if (message.method === "ask/user") {
      const askId = String(params.askId ?? "");
      if (!askId || this.disposed) { return; }
      if (this.sendState === "stopping") {
        // The turn is already stopping: skipping beats letting the Core wait for the timeout.
        // 本轮已在停止：直接跳过，不让 Core 等到超时。
        this.skipAsk(askId);
        return;
      }
      this.pendingAsks.add(askId);
      this.panel.showAsk(askId, toQuestions(params.questions));
      this.panel.setStatus(t("status.waitingAnswer"));
      return;
    }
    if (message.method === "tool/invoke") {
      if (this.connection) { void this.toolRunner.onToolInvoke(params, this.connection); }
      return;
    }
    if (message.method === "tool/cancel") {
      if (this.connection) {
        this.toolRunner.cancel(this.connection, String(params.taskId ?? ""),
          typeof params.invocationId === "string" ? params.invocationId : undefined);
      }
      return;
    }
    if (typeof params.taskId === "string" && params.taskId) {
      if (!this.currentTaskId && (this.sendState === "starting" || this.sendState === "stopping")) {
        this.earlyEvents.push(message);
        return;
      }
      if (params.taskId !== this.currentTaskId) { return; }
    }
    switch (message.method) {
      case "core/hello": {
        const supported = Array.isArray(params.capabilities) && params.capabilities.includes(REVIEW_CAPABILITY);
        this.toolsCapable = supported;
        // Startup order: trust, then ledger and runtime reconciliation, then ordinary work.
        // 启动顺序：先交信任，再核对账本与运行时记录，最后才是正常工作。
        this.pushTrust();
        this.reconcileRuntime();
        // Without the ledger capability after_apply must not write silently.
        // 没有账本能力时 after_apply 不能静默写入。
        this.toolRunner.setEditReview(editReviewMode() === AFTER_APPLY, supported);
        if (this.connection) { void this.refreshReview(this.connection, this.sessionId); }
        if (!supported) {
          this.panel.appendSystem("[兼容模式] Core 不支持持久化变更摘要；请升级 Core 后使用完整写后审阅。当前沿用原权限设置，尚未启用写后审阅模式。");
          // The preview card is what actually runs here, so show that mode.
          // 此时实际行为就是逐次预览，面板如实显示。
          this.panel.setEditMode(false);
        } else {
          this.panel.setEditMode(editReviewMode() === AFTER_APPLY);
        }
        this.panel.setStatus(t("status.ready"));
        this.pushSettings();
        // The roster is Core-owned, so read it as soon as the Core is up.
        // 名册在 Core 里，Core 一就绪就读一次。
        void this.loadTeams();
        break;
      }
      case "session/indexProgress":
        this.panel.setStatus(params.finished === true
          ? t("status.ready")
          : t("status.indexing"));
        break;
      case "memory/pendingChanged": {
        const count = Number(params.count ?? 0);
        if (count > 0) {
          this.panel.setStatus(t("status.memoryPending", count));
        }
        break;
      }
      case "chat/token":
        this.panel.appendToken(String(params.delta ?? ""));
        break;
      case "chat/reasoning":
        // Thinking travels on its own channel and folds above the answer.
        // 思考过程走独立通道，折在正文上方。
        this.panel.appendReasoning(String(params.delta ?? ""));
        break;
      case "chat/toolStart": {
        // One row per invocation: the same key is updated in place by progress/end.
        // 一次调用一行：进度与结束都用同一个 key 原地更新。
        const key = this.stepKey(params) || `call:${++this.stepSeq}`;
        const label = toolLine(params);
        this.toolTraces.set(key, { label, startedAt: Date.now() });
        this.panel.setStep(key, `${label} · ${stateText("running")}`, "running");
        break;
      }
      case "chat/toolProgress": {
        // Progress carries no tool name, so the label comes from the start event.
        // 进度事件不带工具名，标签取自开始事件。
        const key = this.stepKey(params);
        const stage = String(params.stage ?? "running");
        if (!key) { break; }
        const label = this.toolTraces.get(key)?.label || toolLine(params);
        this.panel.setStep(key, `${label} · ${stageText(stage)}`, stage);
        break;
      }
      case "chat/toolEnd": {
        const key = this.stepKey(params);
        if (!key) { break; }
        const trace = this.toolTraces.get(key);
        this.toolTraces.delete(key);
        const ok = params.ok === true;
        const reported = String(params.state ?? "").trim();
        // The Core's structured state wins; ok only fills the gap for old Cores.
        // 以 Core 的结构化状态为准，ok 只给旧版 Core 兜底。
        const state = reported || (ok ? "succeeded" : "failed");
        const summary = flatten(String(params.summary ?? ""), 120);
        const errorCode = String(params.errorCode ?? "").trim();
        const line = [trace?.label || toolLine(params)];
        if (trace) { line.push(seconds(Date.now() - trace.startedAt)); }
        if (summary) { line.push(summary); }
        if (!ok && errorCode) { line.push(errorCode); }
        line.push(stateText(state));
        this.panel.setStep(key, line.join(" · "), state);
        break;
      }
      case "chat/subagent": {
        const subagentId = String(params.subagentId ?? "?");
        // A team member carries an alias and its capability, so the timeline reads
        // 「全栈工程师[write]」 instead of the bare role id.
        // 团队成员会带别名与能力，时间线因此能显示「全栈工程师[write]」。
        const actor = String(params.actor ?? "");
        const capability = String(params.capability ?? "");
        const model = String(params.model ?? "");
        const who = actor || subagentId;
        const label = (model ? `${who}·${model}` : who) + (capability ? `[${capability}]` : "");
        if (params.kind === "start") {
          this.panel.appendSystem(`\n  [子代理] ${label} 开始：${String(params.goal ?? "")}`);
        } else if (params.kind === "end") {
          const ok = params.ok === true;
          const ms = Number(params.durationMs ?? 0);
          const cost = ms > 0 ? `（${(ms / 1000).toFixed(1)}s）` : "";
          const summary = String(params.summary ?? "").slice(0, 120);
          this.panel.appendSystem(`  [子代理] ${label} ${ok ? "完成" : "失败"}${cost}${summary ? `：${summary}` : ""}`);
        }
        break;
      }
      case "chat/artifact": {
        // Blackboard post: one line in the timeline, full text behind 「交付物」.
        // 黑板投稿：时间线一行，全文在「交付物」里看。
        const kind = String(params.kind ?? "note");
        const title = String(params.title ?? "");
        const author = String(params.authorRole ?? "");
        this.panel.appendSystem(`\n  [交付物] [${kind}] ${title || "-"}${author ? " · " + author : ""}`);
        this.panel.setStatus(t("status.artifactsNew"));
        break;
      }
      case "chat/finish":
        this.withdrawConfirms();
        this.withdrawAsks(false);
        // A cancelled call never sends toolEnd, and that must not read as a clean finish.
        // 被取消的调用不会再有 toolEnd，不能因此报成干净收尾。
        const unsettled = this.settleTools();
        this.currentTaskId = null;
        this.sendState = "idle";
        this.panel.finishMessage();
        this.appendUsage(params.usageTotal);
        this.panel.setBusy(false);
        // The three dimensions are read and shown here; status follows the same facts.
        // 三个维度在这里读出并展示；状态行也只跟随这些事实。
        this.showDelivery(params, unsettled);
        // A finished turn is when the ledger becomes actionable again.
        // 本轮结束后账本重新可操作。
        void this.refreshChanges();
        break;
      case "chat/error": {
        this.withdrawConfirms();
        this.withdrawAsks(false);
        const unsettled = this.settleTools();
        const error = (params.error ?? {}) as Record<string, unknown>;
        // A restricted workspace fails here rather than in settings, so offer the
        // trust prompt at the point where the user hit the wall.
        // 受限工作区在这里失败而不是在设置里，因此在用户碰壁的位置给出信任入口。
        if (String(error.code ?? "") === "TRUST_REQUIRED") { void offerTrust(); }
        this.currentTaskId = null;
        this.sendState = "idle";
        this.panel.appendSystem(`\n[错误:${String(error.code ?? "UNKNOWN")}] ${String(error.message ?? "")}`);
        this.panel.finishMessage();
        this.panel.setBusy(false);
        this.panel.setStatus(t("status.error"));
        if (unsettled > 0) {
          // The error says why the turn failed; this says what is still unaccounted for.
          // 错误说明这一轮为什么失败，这条说明还有哪些调用没有结论。
          this.panel.appendSystem(`\n${t("sys.hint", t("msg.unsettledCalls", unsettled))}`);
        }
        // A failed turn may still have landed writes before it failed.
        // 失败的一轮也可能已写入文件。
        void this.refreshChanges();
        break;
      }
      case "chat/notice":
        this.panel.appendSystem(`\n  [提示] ${String(params.text ?? "")}`);
        break;
      case "chat/todos": {
        // The Core sends the whole checklist; render it verbatim.
        // Core 下发整张清单，这里直接渲染。
        this.panel.setTodos(toTodos(params.todos));
        break;
      }
      case "agent/confirm": {
        const confirmId = String(params.confirmId ?? "");
        if (!confirmId || !this.connection || this.sendState === "stopping" || this.pendingConfirms.has(confirmId)) {
          return;
        }
        this.pendingConfirms.set(confirmId, this.connection);
        // One card per implementation phase (D-A): allow it and this phase's
        // writes run automatically; deletes and dangerous commands still stop.
        // 每个实现阶段一张预审卡（D-A）：允许后本阶段写入自动执行，删除与危险命令仍拦。
        if (String(params.kind ?? "") === "preapprove") {
          this.panel.showConfirm(confirmId, t("confirm.teamPreapprove"), preapproveDetail(params),
            t("confirm.allowPhase"));
          this.panel.setStatus(t("status.preApprove"));
          break;
        }
        const server = String(params.server ?? "MCP");
        const tool = String(params.tool ?? "");
        // The card summarises who asks and what it touches; the full JSON sits behind one
        // expansion, so a truncated one-liner never becomes the only copy the user sees.
        // 卡片说明谁在请求、影响哪里；完整 JSON 放在可展开区，截断的一行不是用户能看到的全部。
        this.panel.showConfirm(confirmId, t("confirm.mcpTitle"),
          t("confirm.mcp.scope", server, tool), t("confirm.allowCall"),
          JSON.stringify(params.args ?? {}, null, 2));
        break;
      }
      default:
        break;
    }
  }

  private replyConfirm(confirmId: string, approved: boolean): void {
    const owner = this.pendingConfirms.get(confirmId);
    if (!owner || owner !== this.connection || this.sendState !== "running") { return; }
    this.pendingConfirms.delete(confirmId);
    void owner.request("agent/confirmResult", { confirmId, approved }).then(() => {
      // The Core has the answer: the card may leave "submitting" behind.
      // Core 已收到答复：卡片可以离开「提交中」。
      this.panel.ackConfirm(confirmId, approved);
    }).catch(error => {
      if (owner === this.connection && owner.isAlive()) {
        this.panel.appendSystem(`[错误] 确认结果发送失败：${describe(error)}`);
      }
    });
  }

  private withdrawConfirms(): void {
    for (const id of this.pendingConfirms.keys()) { this.panel.withdrawConfirm(id); }
    this.pendingConfirms.clear();
  }

  private answerAsk(askId: string, answers: AskAnswer[], skipped: boolean): void {
    if (!askId || !this.pendingAsks.delete(askId)) { return; }
    const connection = this.connection;
    if (!connection || !connection.isAlive()) { return; }
    void connection.request("ask/userAnswer", { askId, skipped, answers }).catch(error => {
      if (connection === this.connection && connection.isAlive() && !this.disposed) {
        this.panel.appendSystem(`[错误] 提交回答失败：${describe(error)}`);
      }
    });
    this.panel.setStatus(skipped ? t("status.askSkipped") : t("status.askAnswered"));
  }

  // Withdraw every open question card; ``answer`` also tells the Core it was skipped.
  // 收起所有未回答的提问卡；answer 为真时同时告诉 Core 已跳过。
  private withdrawAsks(answer: boolean): void {
    for (const id of this.pendingAsks) {
      this.panel.withdrawAsk(id);
      if (answer) { this.skipAsk(id); }
    }
    this.pendingAsks.clear();
  }

  private skipAsk(askId: string): void {
    const connection = this.connection;
    if (!connection || !connection.isAlive()) { return; }
    void connection.request("ask/userAnswer", { askId, skipped: true, answers: [] })
      .catch(() => undefined);
  }

  // The Core sums usage over every round; hide the line when none was reported.
  // 用量由 Core 汇总；端点不报用量时不显示。
  private appendUsage(raw: unknown): void {
    if (!raw || typeof raw !== "object") {
      return;
    }
    const usage = raw as Record<string, unknown>;
    const input = Number(usage.in ?? 0);
    const output = Number(usage.out ?? 0);
    if (!input && !output) {
      return;
    }
    this.panel.appendSystem(
      `\n  本轮用量：${formatTokens(input)} 输入 / ${formatTokens(output)} 输出`);
  }

  // Step key per invocation: the Core sends invocationId (falling back to toolCallId).
  // An empty key means a progress/end event we cannot attribute, so it is dropped.
  // 每次调用的步骤键：Core 给 invocationId（退而求其次用 toolCallId）。
  // 取不到时返回空串，进度/结束事件就不能归属到某一行，直接丢弃。
  private stepKey(params: Record<string, unknown>): string {
    return String(params.invocationId ?? "").trim() || String(params.toolCallId ?? "").trim();
  }

  // Rows still open when the turn ends (cancel/failure) never get a toolEnd event.
  // 本轮结束时仍未收尾的行（取消/失败）不会再有结束事件。
  // A missing end event only proves we never heard back; it does not prove the call was
  // cancelled, and its effect may already have landed. The row therefore stays unknown.
  // 缺结束事件只证明我们没收到回音，不证明调用被取消，副作用可能已经发生；所以保留「结果未知」。
  private settleTools(): number {
    let unsettled = 0;
    for (const [key, trace] of this.toolTraces) {
      this.panel.setStep(key, `${trace.label} · ${stateText("unknown")}`, "unknown");
      unsettled++;
    }
    this.toolTraces.clear();
    return unsettled;
  }

  private snapshot(): Record<string, unknown> {
    const snapshot: Record<string, unknown> = { project_root: this.projectRoot };
    const editor = vscode.window.activeTextEditor;
    if (editor && editor.document.uri.scheme === "file") {
      snapshot.current_file = editor.document.uri.fsPath;
    }
    return snapshot;
  }
}

function formatTokens(value: number): string {
  return value < 1000 ? String(value) : `${(value / 1000).toFixed(1)}k`;
}

function describe(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function asArray(value: unknown): Array<Record<string, unknown>> {
  return Array.isArray(value) ? value as Array<Record<string, unknown>> : [];
}

// The Core owns the shape; the Shell only tolerates missing fields.
// 结构由 Core 定义，Shell 只容忍缺失字段。
function toTodos(value: unknown): TodoItem[] {
  return asArray(value)
    .map((item) => ({
      content: String(item.content ?? ""),
      status: String(item.status ?? "pending"),
    }))
    .filter((todo) => todo.content.length > 0);
}

function toEntries(value: unknown): HistoryEntry[] {
  return asArray(value)
    .map((item) => ({
      id: String(item.id ?? ""),
      title: String(item.title ?? ""),
      preview: String(item.preview ?? ""),
      messageCount: Number(item.messageCount ?? 0),
      updatedAt: Number(item.updatedAt ?? 0),
    }))
    .filter((entry) => entry.id.length > 0);
}

// session/search returns sessionId/snippet instead of id/preview.
// session/search 返回 sessionId 与 snippet，而不是 id 与 preview。
function toSearchEntries(value: unknown): HistoryEntry[] {
  return asArray(value)
    .map((item) => ({
      id: String(item.sessionId ?? ""),
      title: String(item.title ?? ""),
      preview: "",
      messageCount: 0,
      updatedAt: Number(item.updatedAt ?? 0),
      snippet: String(item.snippet ?? ""),
    }))
    .filter((entry) => entry.id.length > 0);
}

// ask/user carries Core-normalised questions: options are {label, description} objects.
// ask/user 下发 Core 归一化后的问题：选项是 {label, description} 对象。
function toQuestions(value: unknown): AskQuestion[] {
  return asArray(value)
    .map((item) => ({
      header: String(item.header ?? ""),
      question: String(item.question ?? ""),
      options: Array.isArray(item.options)
        ? (item.options as Array<Record<string, unknown>>)
          .map((option) => ({
            label: String(option.label ?? ""),
            description: String(option.description ?? ""),
          }))
          .filter((option) => option.label.length > 0)
        : [],
      multiSelect: item.multiSelect === true,
      allowCustom: item.allowCustom !== false,
    }))
    .filter((question) => question.question.length > 0);
}

function toMemories(value: unknown): PendingMemory[] {
  return asArray(value)
    .map((item) => ({
      id: String(item.id ?? ""),
      title: String(item.title ?? ""),
      content: String(item.content ?? ""),
      category: String(item.category ?? ""),
      source: String(item.source ?? ""),
    }))
    .filter((item) => item.id.length > 0);
}

// team/list carries members as a list; the selector only needs the count.
// team/list 的 members 是列表，下拉只需要人数。
function toTeams(value: unknown): TeamEntry[] {
  return asArray(value)
    .map((item) => ({
      name: String(item.name ?? ""),
      description: String(item.description ?? ""),
      members: Array.isArray(item.members) ? item.members.length : 0,
      active: item.active === true,
    }))
    .filter((team) => team.name.length > 0);
}

// team/artifacts returns the blackboard in post order; the drawer expands one.
// team/artifacts 按投稿顺序返回黑板，抽屉里展开单条。
function toArtifacts(value: unknown): ArtifactEntry[] {
  return asArray(value).map((item) => ({
    kind: String(item.kind ?? "note"),
    title: String(item.title ?? ""),
    authorRole: String(item.authorRole ?? ""),
    body: String(item.body ?? ""),
  }));
}

// Build the multi-line body of the pre-review card: scope line, plan, files, first diff.
// The Core sends the three content fields; any of them may be empty.
// 预审卡正文：范围说明 + 计划、涉及文件与首个 diff，任一可为空。
function preapproveDetail(params: Record<string, unknown>): string {
  const parts: string[] = [t("confirm.preapprove.scope")];
  const plan = String(params.plan ?? "").trim();
  const diff = String(params.firstDiff ?? "").trim();
  const files = Array.isArray(params.files)
    ? params.files.map((item) => String(item ?? "").trim()).filter((item) => item.length > 0)
    : [];
  if (plan) {
    parts.push(t("preapprove.plan") + "\n" + plan);
  }
  if (files.length) {
    parts.push(t("preapprove.files") + "\n" + files.map((path) => "- " + path).join("\n"));
  }
  if (diff) {
    parts.push(t("preapprove.diff") + "\n" + diff);
  }
  if (parts.length === 1) {
    parts.push(t("preapprove.empty"));
  }
  return parts.join("\n\n");
}

function formatSize(bytes: number): string {
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`;
  }
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

// ------------------------------------------------------------ tool step text

// Tool names, paths and durations stay English on purpose: wrapping Latin identifiers in Chinese
// sentences makes the timeline harder to scan than either language alone.
// 工具名、路径与耗时一律英文：用中文句式包住拉丁标识，比两种语言任一单独使用都难扫读。
const ARG_HINTS = [
  "path", "file", "filePath", "command", "cmd", "query",
  "pattern", "url", "type", "name", "goal",
];

// `read_file · src/main/java/App.java`: the tool name plus its most telling argument.
// 工具名 + 最能说明问题的一个参数。
function toolLine(params: Record<string, unknown>): string {
  const name = String(params.toolName ?? "").trim() || "tool";
  const args = params.args && typeof params.args === "object"
    ? params.args as Record<string, unknown>
    : {};
  const preview = primaryArg(args);
  return preview ? `${name} · ${preview}` : name;
}

function primaryArg(args: Record<string, unknown>): string {
  for (const hint of ARG_HINTS) {
    const value = primitive(args[hint]);
    if (value) { return flatten(value, 72); }
  }
  for (const value of Object.values(args)) {
    const text = primitive(value);
    if (text) { return flatten(text, 72); }
  }
  return "";
}

function primitive(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}

// One line only: tool summaries can carry newlines and megabytes of command output.
// 只留一行：工具摘要可能带换行，命令输出也可能很长。
function flatten(value: string, limit: number): string {
  const flat = value.replace(/\s+/g, " ").trim();
  return flat.length <= limit ? flat : flat.slice(0, limit) + "…";
}

function seconds(millis: number): string {
  return `${(millis / 1000).toFixed(1)}s`;
}

// Waiting/running wording for chat/toolProgress; unknown stages pass through unchanged.
// 进度阶段的等待/执行措辞；未知阶段原样展示。
function stageText(stage: string): string {
  if (stage === "queued") { return "排队中"; }
  if (stage === "awaiting_approval") { return "等待确认"; }
  if (stage === "running") { return "执行中"; }
  return stage;
}

// State words follow the IntelliJ bundle (step.*) so both shells read the same.
// 状态词与 IntelliJ 的 step.* 一致，两端措辞相同。
function stateText(state: string): string {
  switch (state) {
    case "queued": return "排队中";
    case "awaiting_approval": return "等待确认";
    case "running": return "执行中";
    case "succeeded":
    case "applied": return "完成";
    case "failed":
    case "recovery_conflict": return "失败";
    case "cancelled":
    case "not_executed": return "已取消";
    case "unknown": return "结果未知";
    default: return state;
  }
}
