// Webview chat panel (same protocol/UX as the IntelliJ panel).
// Webview 聊天面板（与 IntelliJ 面板同一协议与交互）。

import * as vscode from "vscode";
import type { ReviewSummary } from "./changes/summary";
import { htmlLang, strings, t } from "./strings";
import type { DeliveryCard } from "./ui/deliveryFacts";

type MessageHandler = (text: string) => void;
type StopHandler = () => void;
type ConfirmHandler = (id: string, approved: boolean) => void;
type HistoryHandler = () => void;
type HistoryOpenHandler = (id: string) => void;
type HistoryDeleteHandler = (id: string) => void;
type HistorySearchHandler = (query: string) => void;
type MemoryResolveHandler = (id: string, approve: boolean, content?: string) => void;
type TeamListHandler = () => void;
type TeamSelectHandler = (name: string) => void;
type ArtifactHandler = () => void;
type ChangeActionHandler = (action: "keep" | "undo" | "keep_current", changeId?: string) => void;
type ChangeIdHandler = (changeId: string) => void;
type EditModeHandler = (afterApply: boolean) => void;
type ReadyHandler = () => void;
type AskHandler = (askId: string, answers: AskAnswer[], skipped: boolean) => void;

// One answered question of ``ask/user`` (shape shared with the Core's ask.render()).
// 提问卡的一题回答（与 Core 的 ask.render() 同构）。
export interface AskAnswer {
  index: number;
  picked: string[];
  custom: string;
}

// One question as the Core normalises it: options carry labels plus optional descriptions.
// 一道题（Core 归一化后的形状）：选项带标签与可选说明。
export interface AskOption {
  label: string;
  description: string;
}

export interface AskQuestion {
  header: string;
  question: string;
  options: AskOption[];
  multiSelect: boolean;
  allowCustom: boolean;
}

// One row of the Core-owned checklist (chat/todos).
// Core 维护的任务清单的一行（chat/todos）。
export interface TodoItem {
  content: string;
  status: string;
}

// One stored conversation as returned by ``session/list``.
// 历史列表的一条（来自 session/list）。
export interface HistoryEntry {
  id: string;
  title: string;
  preview: string;
  messageCount: number;
  updatedAt: number;
  // Search hits carry a <mark>-wrapped snippet instead of a message count.
  // 搜索命中带一段 <mark> 包住的正文片段，而不是消息条数。
  snippet?: string;
}

// One review candidate from .agent/memories/_pending (memory/pending).
// 待确认的记忆候选（memory/pending）。
export interface PendingMemory {
  id: string;
  title: string;
  content: string;
  category: string;
  source: string;
}

// One roster entry from ``team/list``.
// 团队名册的一项（team/list）。
export interface TeamEntry {
  name: string;
  description: string;
  members: number;
  active: boolean;
}

// One blackboard item from ``team/artifacts``.
// 团队黑板的一条（team/artifacts）。
export interface ArtifactEntry {
  kind: string;
  title: string;
  authorRole: string;
  body: string;
}

// Host-owned copy of one transcript turn, so a rebuilt webview can be replayed.
// 宿主侧保留的一轮对话：视图重建时用它重放。
interface TranscriptEntry {
  role: "user" | "assistant" | "system" | "reasoning" | string;
  text: string;
}

// One structured tool step (same shape the webview renders in place).
// 一条结构化工具步骤（webview 原地更新同一行）。
interface StepRow {
  key: string;
  text: string;
  state: string;
}

export class ChatPanel implements vscode.WebviewViewProvider {
  static readonly viewId = "agentCoder.chatView";

  private view?: vscode.WebviewView;
  private readonly pending: Array<Record<string, unknown>> = [];
  private onSend?: MessageHandler;
  private onStop?: StopHandler;
  private onConfirm?: ConfirmHandler;
  private onHistoryList?: HistoryHandler;
  private onHistoryOpen?: HistoryOpenHandler;
  private onHistoryDelete?: HistoryDeleteHandler;
  private onHistorySearch?: HistorySearchHandler;
  private onMemoryList?: HistoryHandler;
  private onMemoryResolve?: MemoryResolveHandler;
  private onNewSession?: HistoryHandler;
  private onTeamList?: TeamListHandler;
  private onTeamSelect?: TeamSelectHandler;
  private onArtifacts?: ArtifactHandler;
  private onReview?: ChangeActionHandler;
  private onChangeDiff?: ChangeIdHandler;
  private onChangeOpen?: ChangeIdHandler;
  private onEditMode?: EditModeHandler;
  private onReady?: ReadyHandler;
  private onAsk?: AskHandler;

  constructor(private readonly extensionUri: vscode.Uri) {}

  setHandlers(handlers: {
    onSend?: MessageHandler;
    onStop?: StopHandler;
    onConfirm?: ConfirmHandler;
    onHistoryList?: HistoryHandler;
    onHistoryOpen?: HistoryOpenHandler;
    onHistoryDelete?: HistoryDeleteHandler;
    onHistorySearch?: HistorySearchHandler;
    onMemoryList?: HistoryHandler;
    onMemoryResolve?: MemoryResolveHandler;
    onNewSession?: HistoryHandler;
    onTeamList?: TeamListHandler;
    onTeamSelect?: TeamSelectHandler;
    onArtifacts?: ArtifactHandler;
    onReview?: ChangeActionHandler;
    onChangeDiff?: ChangeIdHandler;
    onChangeOpen?: ChangeIdHandler;
    onEditMode?: EditModeHandler;
    onReady?: ReadyHandler;
    onAsk?: AskHandler;
  }): void {
    this.onSend = handlers.onSend;
    this.onStop = handlers.onStop;
    this.onConfirm = handlers.onConfirm;
    this.onHistoryList = handlers.onHistoryList;
    this.onHistoryOpen = handlers.onHistoryOpen;
    this.onHistoryDelete = handlers.onHistoryDelete;
    this.onHistorySearch = handlers.onHistorySearch;
    this.onMemoryList = handlers.onMemoryList;
    this.onMemoryResolve = handlers.onMemoryResolve;
    this.onNewSession = handlers.onNewSession;
    this.onTeamList = handlers.onTeamList;
    this.onTeamSelect = handlers.onTeamSelect;
    this.onArtifacts = handlers.onArtifacts;
    this.onReview = handlers.onReview;
    this.onChangeDiff = handlers.onChangeDiff;
    this.onChangeOpen = handlers.onChangeOpen;
    this.onEditMode = handlers.onEditMode;
    this.onReady = handlers.onReady;
    this.onAsk = handlers.onAsk;
  }

  resolveWebviewView(view: vscode.WebviewView): void {
    this.view = view;
    view.webview.options = {
      enableScripts: true,
      localResourceRoots: [this.extensionUri],
    };
    view.webview.html = this.render();
    for (const message of this.pending.splice(0)) {
      void view.webview.postMessage(message);
    }
    view.webview.onDidReceiveMessage((message: Record<string, unknown>) => {
      const type = String(message.type ?? "");
      if (type === "send") {
        this.onSend?.(String(message.text ?? ""));
      } else if (type === "stop") {
        this.onStop?.();
      } else if (type === "confirm") {
        this.onConfirm?.(String(message.id ?? ""), Boolean(message.approved));
      } else if (type === "historyList") {
        this.onHistoryList?.();
      } else if (type === "historyOpen") {
        this.onHistoryOpen?.(String(message.id ?? ""));
      } else if (type === "historyDelete") {
        this.onHistoryDelete?.(String(message.id ?? ""));
      } else if (type === "historySearch") {
        this.onHistorySearch?.(String(message.query ?? ""));
      } else if (type === "memoryList") {
        this.onMemoryList?.();
      } else if (type === "memoryResolve") {
        const content = typeof message.content === "string" ? message.content : undefined;
        this.onMemoryResolve?.(String(message.id ?? ""), Boolean(message.approve), content);
      } else if (type === "newSession") {
        this.onNewSession?.();
      } else if (type === "teamList") {
        this.onTeamList?.();
      } else if (type === "teamSelect") {
        this.onTeamSelect?.(String(message.name ?? ""));
      } else if (type === "artifacts") {
        this.onArtifacts?.();
      } else if (type === "review") {
        const action = String(message.action ?? "");
        if (action === "keep" || action === "undo" || action === "keep_current") {
          const changeId = typeof message.changeId === "string" && message.changeId ? message.changeId : undefined;
          this.onReview?.(action, changeId);
        }
      } else if (type === "changeDiff") {
        this.onChangeDiff?.(String(message.changeId ?? ""));
      } else if (type === "changeOpen") {
        this.onChangeOpen?.(String(message.changeId ?? ""));
      } else if (type === "editMode") {
        this.onEditMode?.(Boolean(message.afterApply));
      } else if (type === "askAnswer") {
        const answers = Array.isArray(message.answers) ? message.answers as AskAnswer[] : [];
        this.onAsk?.(String(message.askId ?? ""), answers, Boolean(message.skipped));
      } else if (type === "ready") {
        // The webview was rebuilt (tab reopen, theme swap): replay the whole view model.
        // 视图被重建（重开标签或换主题）时全量重发状态，而不是让它空白。
        this.replay();
        this.onReady?.();
      }
    });
  }

  private post(message: Record<string, unknown>): void {
    if (this.view) {
      void this.view.webview.postMessage(message);
    } else {
      // The view may not be resolved yet; replay once it appears.
      // 视图尚未解析时先缓存，解析后补发。
      this.pending.push(message);
    }
  }

  appendUser(text: string): void {
    this.finishReasoning();
    this.streaming = undefined;
    this.transcript.push({ role: "user", text });
    this.post({ type: "append", role: "user", text });
  }

  // Streaming reasoning (chat/reasoning): its own channel, folded by the webview.
  // 流式思考（chat/reasoning）：单独通道，由视图折叠展示。
  appendReasoning(delta: string): void {
    if (!this.reasoning) {
      this.reasoning = { role: "reasoning", text: "" };
      this.transcript.push(this.reasoning);
      this.post({ type: "reasoning", text: "", fresh: true });
    }
    this.reasoning.text += delta;
    this.post({ type: "reasoning", text: delta });
  }

  finishReasoning(): void {
    if (!this.reasoning) { return; }
    this.reasoning = undefined;
    this.post({ type: "reasoningEnd" });
  }

  appendToken(delta: string): void {
    // The answer starting closes the thinking block, so the two never interleave.
    // 正文一开始就封闭思考块，两者不会交错。
    this.finishReasoning();
    // Accumulate into one assistant turn so a replay does not lose the streaming text.
    // 增量累积到同一条助手消息，重放时不会丢掉流式文本。
    if (!this.streaming) {
      this.streaming = { role: "assistant", text: "" };
      this.transcript.push(this.streaming);
      this.post({ type: "append", role: "assistant", text: "" });
    }
    this.streaming.text += delta;
    this.post({ type: "delta", text: delta });
  }

  finishMessage(): void {
    this.streaming = undefined;
    this.post({ type: "end" });
  }

  appendSystem(text: string): void {
    this.finishReasoning();
    this.streaming = undefined;
    this.transcript.push({ role: "system", text });
    this.post({ type: "append", role: "system", text });
  }

  setBusy(busy: boolean): void {
    this.post({ type: "busy", value: busy });
  }

  setStatus(text: string): void {
    this.post({ type: "status", text });
  }

  // A send that never started hands the draft back; the webview refuses when the user has typed
  // something new in the meantime, so fresh work is never overwritten.
  // 没真正开跑的发送把草稿交回输入框；用户已重新输入时页面会拒收，不会覆盖新内容。
  restoreDraft(text: string): void {
    this.post({ type: "draft", text });
  }

  // Replace the whole checklist; an empty list hides the area.
  // 整表覆盖任务清单；为空时隐藏该区域。
  setTodos(todos: TodoItem[]): void {
    this.post({ type: "todos", todos });
  }

  // Clear the transcript and checklist (new or reopened conversation).
  // 清空对话与清单（新建或重开会话）。
  reset(): void {
    this.transcript.length = 0;
    this.steps.clear();
    this.streaming = undefined;
    this.reasoning = undefined;
    // A different conversation must not inherit the previous strip on replay.
    // 换会话后重放不能带出上一个会话的变更行。
    this.lastSummary = null;
    this.lastDelivery = null;
    this.lastCanAct = false;
    this.lastLock = "";
    this.changeBusy = false;
    this.post({ type: "reset" });
  }

  // Replay one stored turn while reopening a conversation.
  // 重放历史会话的一轮：角色与正文来自 session/get。
  appendHistory(role: string, text: string): void {
    this.streaming = undefined;
    this.reasoning = undefined;
    this.transcript.push({ role, text });
    this.post({ type: "append", role, text });
  }

  showHistory(entries: HistoryEntry[]): void {
    this.post({ type: "history", entries });
  }

  // Search results replace the list rows; the query is echoed for the header.
  // 搜索结果替换列表行，query 回显给标题。
  showHistorySearch(entries: HistoryEntry[], query: string): void {
    this.post({ type: "historySearch", entries, query });
  }

  // Memory review candidates (memory/pending).
  // 记忆候选（memory/pending）。
  showMemories(items: PendingMemory[]): void {
    this.post({ type: "memory", items });
  }

  // One question card per ask/user; the Core waits until an answer or skip arrives.
  // 每次提问一张卡；Core 会等到回答或跳过后继续。
  showAsk(askId: string, questions: AskQuestion[]): void {
    this.post({ type: "ask", askId, questions });
  }

  // Cancelled or timed out on the Core side: drop the card instead of answering late.
  // Core 侧取消或超时：收起卡片，不迟交回答。
  withdrawAsk(askId: string): void {
    this.post({ type: "askWithdraw", askId });
  }

  // ``allowLabel`` states the scope of the approval ("allow this call" vs "allow writes in this
  // phase"); ``args`` keeps the full payload behind an expandable block.
  // allowLabel 说明授权范围（允许本次调用 / 允许本阶段写入）；args 把完整参数放进可展开区。
  showConfirm(id: string, title: string, detail: string,
              allowLabel?: string, args?: string): void {
    this.post({ type: "confirm", id, title, detail, allow: allowLabel ?? "", args: args ?? "" });
  }

  withdrawConfirm(id: string): void {
    this.post({ type: "confirmWithdraw", id });
  }

  // The answer reached the Core: flip "submitting" to the settled verdict. A lost response
  // leaves the card at "submitting", which is what tells the user to verify instead of resend.
  // 答复已到达 Core：把「提交中」换成最终结论。响应丢失时卡片停在「提交中」，提醒核对而不是重发。
  ackConfirm(id: string, approved: boolean): void {
    this.post({ type: "confirmAck", id, approved });
  }

  // Roster for the toolbar selector; ``active`` is the team the Core reports as on.
  // 工具栏下拉的名册；active 是 Core 报告的当前团队。
  setTeams(teams: TeamEntry[], active: string): void {
    this.post({ type: "teams", teams, active });
  }

  // Blackboard items; the webview expands one inline when it is clicked.
  // 黑板交付物；点击某一条时在面板内展开全文。
  showArtifacts(items: ArtifactEntry[]): void {
    this.post({ type: "artifacts", items });
  }

  // ------------------------------------------------------------ change review

  // Rows shown in the pending-changes strip: only states the user can still act on.
  // 待处理变更只保留用户还能处置的状态。
  private static readonly OPEN_STATUSES = new Set(["pending", "conflict", "prepared", "recovery_conflict"]);

  private lastSummary: ReviewSummary | null = null;
  // The delivery card of the finished turn; a rebuilt webview repaints it from here.
  // 已结束那一轮的交付卡；视图重建时从这里重画。
  private lastDelivery: { card: DeliveryCard; evidence: string } | null = null;
  private lastCanAct = true;
  // Why the ledger buttons are disabled, already localized; empty means actionable.
  // 账本按钮为什么不可用（已本地化）；空串表示可用。
  private lastLock = "";
  private changeBusy = false;
  private editModeAfterApply = true;
  private readonly transcript: TranscriptEntry[] = [];
  private readonly steps = new Map<string, StepRow>();
  private streaming?: TranscriptEntry;
  // Reasoning folds into one block above the answer; it never mixes into the answer text.
  // 思考过程折在正文上方，从不混进正文。
  private reasoning?: TranscriptEntry;

  // Whole summary in, filtered rows out: the webview never needs the revision arithmetic.
  // 整份摘要进，筛选后的行出去：webview 不接触 revision 运算。
  setChanges(summary: ReviewSummary | null, canAct: boolean, lock = ""): void {
    this.lastSummary = summary;
    this.setChangeGate(canAct, lock);
  }

  // Restate the gate against the cached rows: no summary re-read, no revision arithmetic.
  // A dead button without a visible reason is the defect this method exists to avoid.
  // 用缓存的行重述门限：不重新读摘要，也不碰 revision 运算。
  // 「没有原因的死按钮」正是这个方法要消除的问题。
  setChangeGate(canAct: boolean, lock: string): void {
    this.lastCanAct = canAct;
    this.lastLock = lock;
    this.post({ type: "changes", rows: ChatPanel.rowsOf(this.lastSummary),
      revision: this.lastSummary?.revision ?? 0, canAct, lock });
  }

  private static rowsOf(summary: ReviewSummary | null): Array<Record<string, unknown>> {
    return (summary?.changes ?? [])
      .filter(change => ChatPanel.OPEN_STATUSES.has(change.status))
      .map(change => ({
        id: change.id,
        path: change.path,
        kind: change.kind,
        status: change.status,
        addedLines: change.addedLines,
        deletedLines: change.deletedLines,
      }));
  }

  // One delivery card per turn: the first call mounts it, later ones repaint the same one.
  // 一轮一张交付卡：首次挂载，之后原地重绘。
  showDelivery(card: DeliveryCard, evidence: string): void {
    this.postDelivery(card, evidence, true);
  }

  updateDelivery(card: DeliveryCard, evidence: string): void {
    this.postDelivery(card, evidence, false);
  }

  private postDelivery(card: DeliveryCard, evidence: string, fresh: boolean): void {
    this.lastDelivery = { card, evidence };
    this.post({ type: "delivery", rows: card, evidence, fresh });
  }

  // Only the ledger buttons are disabled while busy; Diff stays clickable.
  // 忙碌时只禁用账本动作，Diff 仍可点。
  setChangeBusy(busy: boolean): void {
    this.changeBusy = busy;
    this.post({ type: "changesBusy", value: busy });
  }

  // Selected = review after write (the default); the label states the mode.
  // 选中 = 写入后审阅（默认）；文案直接说明模式。
  setEditMode(afterApply: boolean): void {
    this.editModeAfterApply = afterApply;
    this.post({ type: "editMode", afterApply });
  }

  // One row per tool invocation: same key updates in place instead of appending.
  // 一次工具调用一行：同 key 原地更新，不重复追加。
  setStep(key: string, text: string, state: string): void {
    const row = { key, text, state };
    this.steps.set(key, row);
    this.post({ type: "step", ...row });
  }

  // Full state replay after the webview was rebuilt; the transcript is host-owned so it survives.
  // 视图重建后全量重发：对话存于宿主侧，重开标签不丢。
  private replay(): void {
    this.post({
      type: "replay",
      entries: this.transcript.map(entry => ({ role: entry.role, text: entry.text })),
      steps: [...this.steps.values()],
    });
    this.post({ type: "changes", rows: ChatPanel.rowsOf(this.lastSummary),
      revision: this.lastSummary?.revision ?? 0, canAct: this.lastCanAct, lock: this.lastLock });
    this.post({ type: "changesBusy", value: this.changeBusy });
    this.post({ type: "editMode", afterApply: this.editModeAfterApply });
    if (this.lastDelivery) {
      this.post({ type: "delivery", rows: this.lastDelivery.card,
        evidence: this.lastDelivery.evidence, fresh: true });
    }
  }

  private render(): string {
    const nonce = Array.from({ length: 16 }, () =>
      "abcdefghijklmnopqrstuvwxyz0123456789"[Math.floor(Math.random() * 36)]).join("");
    // Static labels come from t(); the page gets the whole table once for its dynamic rows.
    // 静态标签用 t()；动态行则把整张表注入页面一次。
    const labels = JSON.stringify(strings());
    return `<!DOCTYPE html>
<html lang="${htmlLang()}">
<head>
<meta charset="UTF-8" />
<meta http-equiv="Content-Security-Policy"
      content="default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-${nonce}';" />
<style>
  body { font-family: var(--vscode-font-family); font-size: 13px; margin: 0; padding: 8px;
         display: flex; flex-direction: column; height: 100vh; box-sizing: border-box;
         color: var(--vscode-foreground); background: var(--vscode-sideBar-background); }
  #status { color: var(--vscode-descriptionForeground); margin-bottom: 6px; font-size: 12px; }
  #todos { border-bottom: 1px solid var(--vscode-panel-border, #444); margin-bottom: 6px;
           padding-bottom: 4px; max-height: 25vh; overflow-y: auto; }
  .todo-head { color: var(--vscode-descriptionForeground); cursor: pointer; font-size: 12px; }
  .todo-row { padding-left: 10px; }
  .todo-row.active { font-weight: bold; }
  #log { white-space: pre-wrap; word-break: break-word; overflow-y: auto; flex: 1; min-height: 80px; }
  #jump { height: 0; text-align: center; }
  #jumpLatest { position: relative; top: -32px; font-size: 11px; padding: 2px 10px;
                border: 1px solid var(--vscode-focusBorder); border-radius: 10px; }
  #bar { display: flex; gap: 6px; margin-bottom: 6px; }
  #history { max-height: 40vh; overflow-y: auto; margin-bottom: 6px;
             border: 1px solid var(--vscode-input-border, #555); }
  #historySearch { width: 100%; box-sizing: border-box; margin: 4px 0;
                   background: var(--vscode-input-background); color: var(--vscode-input-foreground);
                   border: 1px solid var(--vscode-input-border, #555); }
  #memory { max-height: 45vh; overflow-y: auto; margin-bottom: 6px;
            border: 1px solid var(--vscode-input-border, #555); }
  .mrow { padding: 5px 6px; border-bottom: 1px solid var(--vscode-panel-border, #444); }
  .mtitle { font-weight: bold; }
  .mtext { word-break: break-word; }
  .mmeta { color: var(--vscode-descriptionForeground); font-size: 11px; }
  .mact { display: flex; gap: 4px; margin-top: 3px; }
  .mact button { padding: 2px 8px; }
  mark { background: transparent; font-weight: bold; color: inherit; }
  .hrow { display: flex; align-items: center; gap: 6px; padding: 4px 6px; cursor: pointer; }
  .hrow:hover { background: var(--vscode-list-hoverBackground); }
  .hmain { flex: 1; min-width: 0; }
  .htitle { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .hmeta { color: var(--vscode-descriptionForeground); font-size: 11px; }
  .hdel { padding: 0 6px; background: transparent; color: var(--vscode-descriptionForeground); }
  .hdel:hover { color: var(--vscode-errorForeground); }
  .user { color: var(--vscode-textLink-foreground); margin-top: 8px; }
  .system { color: var(--vscode-descriptionForeground); font-style: italic; }
  .confirm { border: 1px solid var(--vscode-input-border, #555); padding: 6px; margin: 6px 0; }
  .confirm .ctitle { font-weight: bold; margin-bottom: 4px; }
  .confirm .cdetail { white-space: pre-wrap; word-break: break-word;
                      font-family: var(--vscode-editor-font-family, monospace); }
  .confirm button { margin-right: 6px; margin-top: 6px; }
  .confirm .cverdict { margin-top: 6px; font-size: 12px; color: var(--vscode-descriptionForeground); }
  .confirm .cargs { margin-top: 6px; font-size: 12px; }
  .confirm .cargs pre { white-space: pre-wrap; word-break: break-word; max-height: 30vh;
                        overflow: auto; margin: 4px 0 0 0; }
  .reasoning { color: var(--vscode-descriptionForeground); font-size: 12px; margin: 4px 0; }
  .reasoning summary { cursor: pointer; }
  .reasoning .rbody { white-space: pre-wrap; word-break: break-word; padding: 2px 0 2px 10px; }
  .ask { border: 1px solid var(--vscode-input-border, #555); padding: 6px; margin: 6px 0; }
  .ask .q { margin-bottom: 6px; }
  .ask .qhead { font-weight: bold; margin-bottom: 4px; }
  .ask .qopts { display: flex; flex-wrap: wrap; gap: 4px; }
  .ask .qopt { background: transparent; color: var(--vscode-foreground);
              border: 1px solid var(--vscode-input-border, #555); padding: 2px 8px; font-size: 12px; }
  .ask .qopt.on { border-color: var(--vscode-focusBorder);
                  background: var(--vscode-button-background); color: var(--vscode-button-foreground); }
  .ask .qcustom { width: 100%; box-sizing: border-box; margin-top: 4px;
                  background: var(--vscode-input-background); color: var(--vscode-input-foreground);
                  border: 1px solid var(--vscode-input-border, #555); font-size: 12px; }
  .ask .qacts { display: flex; gap: 6px; margin-top: 6px; }
  .ask .qacts button.ghost { background: transparent; color: var(--vscode-textLink-foreground); }
  #input { width: 100%; box-sizing: border-box; min-height: 48px; max-height: 180px; resize: none;
           overflow-y: auto; background: var(--vscode-input-background); color: var(--vscode-input-foreground);
           border: 1px solid var(--vscode-input-border, #555); }
  #row { display: flex; gap: 6px; margin-top: 6px; align-items: center; }
  #row #spacer { flex: 1; }
  #editMode { background: transparent; color: var(--vscode-descriptionForeground);
              border: 1px solid var(--vscode-input-border, #555); font-size: 11px; padding: 3px 8px; }
  #editMode.on { color: var(--vscode-foreground); border-color: var(--vscode-focusBorder); }
  .step { color: var(--vscode-descriptionForeground); font-size: 12px; padding-left: 10px;
          overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .step.running { color: var(--vscode-foreground); }
  .step.failed { color: var(--vscode-errorForeground); }
  .delivery { border: 1px solid var(--vscode-panel-border, #444); border-radius: 6px;
              padding: 6px 8px; margin: 8px 0; }
  .delivery .dtitle { font-weight: bold; margin-bottom: 4px; }
  .delivery .drow { display: flex; gap: 6px; font-size: 12px; line-height: 1.5; }
  .delivery .dlabel { flex: 0 0 auto; min-width: 64px; color: var(--vscode-descriptionForeground); }
  .delivery .dvalue { flex: 1; min-width: 0; white-space: pre-wrap; word-break: break-word; }
  .delivery .devidence { margin-top: 4px; color: var(--vscode-descriptionForeground);
                         font-size: 11px; word-break: break-word; }
  #changes { border-top: 1px solid var(--vscode-panel-border, #444); margin-top: 6px;
             padding-top: 4px; }
  .chead { display: flex; align-items: center; gap: 6px; font-size: 12px;
           color: var(--vscode-descriptionForeground); }
  .chead .ctitle { flex: 1; }
  .crows { max-height: 30vh; overflow-y: auto; }
  .crow { display: flex; align-items: center; gap: 5px; padding: 2px 4px; font-size: 12px; }
  .crow:hover { background: var(--vscode-list-hoverBackground); }
  .ckind { width: 12px; font-weight: bold; text-align: center; }
  .ckind.created { color: var(--vscode-gitDecoration-addedResourceForeground, #81b88b); }
  .ckind.deleted { color: var(--vscode-gitDecoration-deletedResourceForeground, #c74e39); }
  .cpath { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .ccount { color: var(--vscode-descriptionForeground); font-size: 11px; }
  .cstatus { font-size: 11px; color: var(--vscode-descriptionForeground); }
  .cstatus.conflict { color: var(--vscode-errorForeground); }
  .clock { color: var(--vscode-descriptionForeground); font-size: 11px; padding: 1px 0 2px 0; }
  .cacts { display: flex; gap: 3px; }
  .cacts button { padding: 0 6px; font-size: 11px; }
  .cacts button.ghost { background: transparent; color: var(--vscode-textLink-foreground); }
  #teamRow { display: flex; align-items: center; gap: 6px; margin-bottom: 6px; font-size: 12px;
             color: var(--vscode-descriptionForeground); }
  #team { flex: 1; min-width: 0; background: var(--vscode-dropdown-background, var(--vscode-input-background));
          color: var(--vscode-dropdown-foreground, var(--vscode-input-foreground));
          border: 1px solid var(--vscode-dropdown-border, var(--vscode-input-border, #555)); }
  #artifacts { max-height: 40vh; overflow-y: auto; margin-bottom: 6px;
               border: 1px solid var(--vscode-input-border, #555); }
  .arow { padding: 4px 6px; border-bottom: 1px solid var(--vscode-panel-border, #444); cursor: pointer; }
  .arow:hover { background: var(--vscode-list-hoverBackground); }
  .ameta { color: var(--vscode-descriptionForeground); font-size: 11px; }
  .abody { white-space: pre-wrap; word-break: break-word; font-family: var(--vscode-editor-font-family, monospace);
           background: var(--vscode-textCodeBlock-background, transparent); padding: 4px; margin-top: 4px; }
  button { background: var(--vscode-button-background); color: var(--vscode-button-foreground);
           border: none; padding: 4px 10px; cursor: pointer; }
  button:disabled { opacity: .5; cursor: default; }
  /* Honour the platform's reduced-motion preference; motion is never the only feedback. */
  /* 跟随平台「减少动画」偏好：动效从不承担唯一反馈。 */
  @media (prefers-reduced-motion: reduce) {
    *, *::before, *::after { animation: none !important; transition: none !important; }
  }
</style>
</head>
<body>
  <div id="bar">
    <button id="historyBtn">${t("bar.history")}</button>
    <button id="memoryBtn">${t("bar.memory")}</button>
    <button id="artifactsBtn">${t("bar.artifacts")}</button>
    <button id="newBtn">${t("bar.newSession")}</button>
  </div>
  <div id="teamRow"><span>${t("bar.team")}</span><select id="team"><option value="">${t("team.none")}</option></select></div>
  <div id="artifacts" hidden></div>
  <div id="history" hidden>
    <input id="historySearch" placeholder="${t("history.search")}" />
    <div id="historyList"></div>
  </div>
  <div id="memory" hidden></div>
  <div id="todos" hidden></div>
  <div id="log" role="region" aria-label="${t("a11y.transcript")}"></div>
  <div id="jump" hidden><button id="jumpLatest">${t("jump.latest")}</button></div>
  <div id="changes" hidden></div>
  <div id="status" role="status" aria-live="polite" aria-atomic="true">${t("status.starting")}</div>
  <textarea id="input" aria-label="${t("input.placeholder")}" placeholder="${t("input.placeholder")}"></textarea>
  <div id="row">
    <button id="editMode" class="on">${t("editMode.after")}</button>
    <span id="spacer"></span>
    <button id="send">${t("send")}</button>
    <button id="stop" disabled>${t("stop")}</button>
  </div>
<script nonce="${nonce}">
  const vscode = acquireVsCodeApi();
  // Localized chrome injected once by the host, so the page never hard-codes a language.
  // 宿主一次性注入的界面文案表，页面本身不写死语言。
  const S = ${labels};
  function L(key, ...args) {
    const template = S[key] === undefined ? key : S[key];
    return template.replace(/\\{(\\d+)\\}/g, (match, index) =>
      args[Number(index)] === undefined ? match : String(args[Number(index)]));
  }
  const log = document.getElementById("log");
  const status = document.getElementById("status");
  const todoBox = document.getElementById("todos");
  const historyBox = document.getElementById("history");
  const historyList = document.getElementById("historyList");
  const historySearch = document.getElementById("historySearch");
  const historyBtn = document.getElementById("historyBtn");
  const memoryBox = document.getElementById("memory");
  const memoryBtn = document.getElementById("memoryBtn");
  const newBtn = document.getElementById("newBtn");
  const artifactsBtn = document.getElementById("artifactsBtn");
  const artifactsBox = document.getElementById("artifacts");
  const teamSelect = document.getElementById("team");
  const input = document.getElementById("input");
  const send = document.getElementById("send");
  const stop = document.getElementById("stop");
  const changesBox = document.getElementById("changes");
  const editModeBtn = document.getElementById("editMode");
  const jumpBox = document.getElementById("jump");
  const jumpLatest = document.getElementById("jumpLatest");
  let current = null;
  let todoItems = [];
  let todosCollapsed = false;
  let historyEntries = [];
  let historySearchTimer = null;
  let memoryItems = [];
  let artifactItems = [];
  let changeRows = [];
  let changeCanAct = true;
  let changeBusy = false;
  // Visible reason for the disabled ledger buttons; empty means actionable.
  // 账本按钮禁用时的可见原因；空串表示可用。
  let changeLock = "";
  let editModeAfter = true;
  const stepRows = new Map();
  const askCards = new Map();
  let reasoningBody = null;
  let pendingDelta = "";
  let deltaTimer = null;
  // Follow policy shared with IntelliJ: only a user gesture changes it, a programmatic scroll
  // never does, and the badge counts messages and steps rather than tokens.
  // 与 IntelliJ 一致的跟随策略：只有用户手势能改变它，程序滚动不算；角标只数消息与步骤，不数 token。
  const SLACK = 24;
  let followLatest = true;
  let pendingNew = 0;
  let suppressScroll = false;
  let lastLogTop = 0;

  const TODO_MARKS = {
    pending: "☐",
    in_progress: "◐",
    completed: "☑",
    cancelled: "☒",
  };

  function todoDone(item) {
    return item.status === "completed" || item.status === "cancelled";
  }

  function renderTodos() {
    todoBox.textContent = "";
    if (!todoItems.length) {
      todoBox.hidden = true;
      return;
    }
    todoBox.hidden = false;
    const done = todoItems.filter(todoDone).length;
    const head = document.createElement("div");
    head.className = "todo-head";
    head.textContent = (todosCollapsed ? "▸ " : "▾ ") + L("todos.title") + " " + done + "/" + todoItems.length
      + (todosCollapsed && done === todoItems.length ? L("todos.done") : "");
    head.addEventListener("click", () => {
      todosCollapsed = !todosCollapsed;
      renderTodos();
    });
    todoBox.appendChild(head);
    if (todosCollapsed) return;
    for (const item of todoItems) {
      const row = document.createElement("div");
      row.className = "todo-row" + (item.status === "in_progress" ? " active" : "");
      row.textContent = (TODO_MARKS[item.status] || "☐") + " " + item.content;
      todoBox.appendChild(row);
    }
  }

  function distanceFromBottom() {
    return Math.max(0, log.scrollHeight - log.scrollTop - log.clientHeight);
  }

  function scrollToTail() {
    suppressScroll = true;
    log.scrollTop = log.scrollHeight;
    // The scroll event lands after this task; the flag must survive until then.
    // scroll 事件在本任务之后到达，标记要撑到那时。
    requestAnimationFrame(() => { suppressScroll = false; });
    renderJump();
  }

  function followTail() {
    if (followLatest) scrollToTail();
    else { pendingNew += 1; renderJump(); }
  }

  function renderJump() {
    const show = !followLatest || distanceFromBottom() > SLACK;
    jumpBox.hidden = !show;
    if (show) {
      jumpLatest.textContent = pendingNew > 0 ? L("jump.new", pendingNew) : L("jump.latest");
    }
  }

  // Only a moved scrollTop proves a gesture: content growth and layout leave it alone.
  // 只有 scrollTop 真的变了才能证明是滚动手势：内容变长与布局都不会动它。
  log.addEventListener("scroll", () => {
    const top = log.scrollTop;
    const moved = Math.abs(top - lastLogTop) > 1;
    lastLogTop = top;
    if (!moved || suppressScroll) return;
    if (distanceFromBottom() <= SLACK) {
      followLatest = true;
      pendingNew = 0;
    } else {
      followLatest = false;
    }
    renderJump();
  });

  jumpLatest.addEventListener("click", () => {
    // The one explicit resume: the user asked for the tail.
    // 唯一的显式恢复：用户自己要求回到最新。
    followLatest = true;
    pendingNew = 0;
    scrollToTail();
  });

  // 40 ms token batching: one DOM write per frame, scroll only while following.
  // token 按 40 ms 合批：每帧一次 DOM 写入，只在跟随状态下贴底。
  function flushDelta() {
    if (deltaTimer) {
      clearTimeout(deltaTimer);
      deltaTimer = null;
    }
    if (!pendingDelta) return;
    if (!current) current = block("assistant", "助手：");
    current.textContent += pendingDelta;
    pendingDelta = "";
    // Streamed text never counts as news: one answer stays one item in the badge.
    // 流式正文从不计入新内容：一段回答在角标里始终只算一条。
    if (followLatest) scrollToTail();
  }

  function block(role, text) {
    const div = document.createElement("div");
    div.className = role;
    div.textContent = text;
    log.appendChild(div);
    return div;
  }

  // ------------------------------------------------------------ change panel

  const STATUS_TEXT = { pending: L("changes.pending"), conflict: L("changes.conflict"),
    prepared: L("changes.prepared"), recovery_conflict: L("changes.prepared") };
  const KIND_TEXT = { created: "A", modified: "M", deleted: "D" };

  function actionButton(label, message, disabled) {
    const button = document.createElement("button");
    button.textContent = label;
    button.disabled = !!disabled;
    button.addEventListener("click", () => vscode.postMessage(message));
    return button;
  }

  function renderChanges() {
    changesBox.textContent = "";
    if (!changeRows.length) {
      changesBox.hidden = true;
      return;
    }
    changesBox.hidden = false;
    const head = document.createElement("div");
    head.className = "chead";
    const title = document.createElement("span");
    title.className = "ctitle";
    title.textContent = L("changes.title", changeRows.length);
    head.appendChild(title);
    const acts = document.createElement("span");
    acts.className = "cacts";
    const ledgerDisabled = !changeCanAct || changeBusy;
    const hasPending = changeRows.some(row => row.status === "pending");
    // The count says which files "all" covers: this session's set, nothing outside it.
    // 数量说明「全部」覆盖哪些文件：本会话这一个集合，不含其它集合。
    const keepAll = actionButton(L("changes.keepAll.count", changeRows.length),
      { type: "review", action: "keep" }, ledgerDisabled || !hasPending);
    keepAll.title = L("changes.keepAll.tip");
    const undoAll = actionButton(L("changes.undoAll.count", changeRows.length),
      { type: "review", action: "undo" }, ledgerDisabled || !hasPending);
    undoAll.title = L("changes.undoAll.tip");
    acts.appendChild(keepAll);
    acts.appendChild(undoAll);
    head.appendChild(acts);
    changesBox.appendChild(head);
    // Visible text, not a tooltip on a button nobody can focus.
    // 写成可见文字，而不是挂在不可聚焦按钮上的 tooltip。
    if (changeLock) {
      const lock = document.createElement("div");
      lock.className = "clock";
      lock.textContent = changeLock;
      changesBox.appendChild(lock);
    }

    const rows = document.createElement("div");
    rows.className = "crows";
    for (const row of changeRows) {
      rows.appendChild(changeRow(row, ledgerDisabled));
    }
    changesBox.appendChild(rows);
  }

  function changeRow(row, ledgerDisabled) {
    const line = document.createElement("div");
    line.className = "crow";
    const kind = document.createElement("span");
    kind.className = "ckind " + row.kind;
    kind.textContent = KIND_TEXT[row.kind] || "M";
    line.appendChild(kind);
    const path = document.createElement("span");
    path.className = "cpath";
    path.textContent = row.path;
    path.title = row.path;
    line.appendChild(path);
    if (row.addedLines !== null || row.deletedLines !== null) {
      const count = document.createElement("span");
      count.className = "ccount";
      count.textContent = "+" + (row.addedLines ?? 0) + "/-" + (row.deletedLines ?? 0);
      line.appendChild(count);
    }
    const status = document.createElement("span");
    status.className = "cstatus" + (row.status === "conflict" ? " conflict" : "");
    status.textContent = STATUS_TEXT[row.status] || row.status;
    line.appendChild(status);

    const acts = document.createElement("span");
    acts.className = "cacts";
    // Diff stays usable while busy: it only reads the ledger.
    // Diff 只读账本，忙态下仍可点。
    const diff = actionButton(L("changes.diff"), { type: "changeDiff", changeId: row.id }, false);
    diff.className = "ghost";
    acts.appendChild(diff);
    if (row.status === "pending") {
      acts.appendChild(actionButton(L("changes.keep"), { type: "review", action: "keep", changeId: row.id }, ledgerDisabled));
      acts.appendChild(actionButton(L("changes.undo"), { type: "review", action: "undo", changeId: row.id }, ledgerDisabled));
    } else if (row.status === "conflict") {
      if (row.kind !== "deleted") {
        const open = actionButton(L("changes.open"), { type: "changeOpen", changeId: row.id }, false);
        open.className = "ghost";
        acts.appendChild(open);
      }
      acts.appendChild(actionButton(L("changes.release"), { type: "review", action: "keep_current", changeId: row.id }, ledgerDisabled));
    } else if (row.kind !== "deleted") {
      const open = actionButton(L("changes.open"), { type: "changeOpen", changeId: row.id }, false);
      open.className = "ghost";
      acts.appendChild(open);
    }
    line.appendChild(acts);
    return line;
  }

  // ------------------------------------------------ delivery card

  // One card per turn: "fresh" mounts a new one, otherwise the current card is repainted in
  // place so a late ledger read never stacks a second card under the first.
  // 一轮一张卡：fresh 挂新卡，否则原地重绘当前卡，晚到的账本不会叠出第二张。
  let deliveryBox = null;
  const DELIVERY_ROWS = ["execution", "verification", "review", "unresolved"];

  function renderDelivery(message) {
    const rows = message.rows || {};
    if (message.fresh === true || !deliveryBox || !deliveryBox.isConnected) {
      deliveryBox = document.createElement("div");
      deliveryBox.className = "delivery";
      deliveryBox.setAttribute("role", "group");
      log.appendChild(deliveryBox);
      followTail();
    } else if (followLatest) {
      scrollToTail();
    }
    deliveryBox.textContent = "";
    const title = document.createElement("div");
    title.className = "dtitle";
    title.textContent = L("delivery.title");
    title.title = L("delivery.tip");
    deliveryBox.appendChild(title);
    for (const name of DELIVERY_ROWS) {
      const row = rows[name];
      if (!row || !Array.isArray(row.segments)) continue;
      const line = document.createElement("div");
      line.className = "drow";
      const label = document.createElement("span");
      label.className = "dlabel";
      label.textContent = L(String(row.labelKey || name));
      line.appendChild(label);
      const value = document.createElement("span");
      value.className = "dvalue";
      // Segments arrive as keys plus counts; the webview owns the wording.
      // 片段是键与计数，措辞由页面负责。
      value.textContent = row.segments
        .map(segment => L(String(segment.key || ""), ...(segment.args || [])))
        .join(L("delivery.separator"));
      line.appendChild(value);
      deliveryBox.appendChild(line);
    }
    const evidence = String(message.evidence || "");
    if (evidence) {
      const line = document.createElement("div");
      line.className = "devidence";
      line.textContent = L("delivery.evidence") + ": " + evidence;
      line.title = evidence;
      deliveryBox.appendChild(line);
    }
  }

  function applyEditMode(afterApply) {
    editModeAfter = !!afterApply;
    editModeBtn.textContent = editModeAfter ? L("editMode.after") : L("editMode.before");
    editModeBtn.className = editModeAfter ? "on" : "";
  }

  // Same key updates the same row: one line per tool invocation.
  // 同一 key 更新同一行：一次工具调用一行。
  function upsertStep(key, text, state) {
    let row = stepRows.get(key);
    const fresh = !row;
    if (fresh) {
      row = document.createElement("div");
      row.className = "step";
      log.appendChild(row);
      stepRows.set(key, row);
    }
    row.textContent = text;
    row.className = "step " + (state === "failed" || state === "unknown" ? "failed"
      : state === "running" || state === "awaiting_approval" || state === "queued" ? "running" : "done");
    // One badge per call, not one per progress event.
    // 每次调用只记一条角标，不按进度事件重复计数。
    if (fresh) followTail();
    else if (followLatest) scrollToTail();
  }

  function timeText(ms) {
    if (!ms) return "";
    return new Date(ms).toLocaleString();
  }

  // ------------------------------------------------ reasoning + ask cards

  // One folded block per thinking phase: details/summary owns the expand state.
  // 每个思考阶段一个折叠块：展开状态由 details/summary 管理。
  function reasoningStart() {
    const box = document.createElement("details");
    box.className = "reasoning";
    const head = document.createElement("summary");
    head.textContent = L("reasoning.title");
    box.appendChild(head);
    reasoningBody = document.createElement("div");
    reasoningBody.className = "rbody";
    box.appendChild(reasoningBody);
    log.appendChild(box);
    return box;
  }

  function appendReasoning(text, fresh) {
    if (fresh || !reasoningBody) reasoningStart();
    reasoningBody.textContent += text;
    if (followLatest) scrollToTail();
  }

  function dropAsk(askId) {
    const card = askCards.get(askId);
    if (!card) return;
    card.remove();
    askCards.delete(askId);
  }

  // One card per ask/user: options toggle, optional free text, submit or skip.
  // 每次提问一张卡：选项可切换、可自由输入、可提交或跳过。
  function renderAsk(message) {
    const askId = String(message.askId || "");
    if (!askId || askCards.has(askId)) return;
    const questions = Array.isArray(message.questions) ? message.questions : [];
    const card = document.createElement("div");
    card.className = "ask";
    const picks = questions.map(() => new Set());
    const customs = questions.map(() => "");
    questions.forEach((question, index) => {
      const box = document.createElement("div");
      box.className = "q";
      const head = document.createElement("div");
      head.className = "qhead";
      head.textContent = (question.header ? question.header + " · " : "") + String(question.question || "");
      box.appendChild(head);
      const options = Array.isArray(question.options) ? question.options : [];
      if (options.length) {
        const strip = document.createElement("div");
        strip.className = "qopts";
        const marks = new Map();
        options.forEach(option => {
          const label = String((option && option.label) || "");
          if (!label) return;
          const button = document.createElement("button");
          button.className = "qopt";
          button.textContent = label;
          if (option.description) button.title = String(option.description);
          button.addEventListener("click", () => {
            const chosen = picks[index];
            if (question.multiSelect) {
              if (chosen.has(label)) chosen.delete(label);
              else chosen.add(label);
            } else {
              chosen.clear();
              chosen.add(label);
            }
            for (const [name, node] of marks) node.className = "qopt" + (chosen.has(name) ? " on" : "");
          });
          marks.set(label, button);
          strip.appendChild(button);
        });
        box.appendChild(strip);
      }
      if (question.allowCustom !== false) {
        const custom = document.createElement("input");
        custom.className = "qcustom";
        custom.placeholder = options.length ? L("ask.other") : L("ask.input");
        custom.addEventListener("input", () => { customs[index] = custom.value; });
        box.appendChild(custom);
      }
      card.appendChild(box);
    });
    const acts = document.createElement("div");
    acts.className = "qacts";
    const submit = document.createElement("button");
    submit.textContent = L("ask.submit");
    submit.addEventListener("click", () => {
      const answers = questions.map((question, index) => ({
        index,
        picked: [...picks[index]],
        custom: (customs[index] || "").trim(),
      }));
      vscode.postMessage({ type: "askAnswer", askId, answers, skipped: false });
      dropAsk(askId);
    });
    const skip = document.createElement("button");
    skip.className = "ghost";
    skip.textContent = L("ask.skip");
    skip.addEventListener("click", () => {
      vscode.postMessage({ type: "askAnswer", askId, answers: [], skipped: true });
      dropAsk(askId);
    });
    acts.appendChild(submit);
    acts.appendChild(skip);
    card.appendChild(acts);
    askCards.set(askId, card);
    log.appendChild(card);
    followTail();
  }

  // session/search wraps hits in <mark>; build real nodes instead of innerHTML.
  // session/search 用 <mark> 包住命中片段，这里用 DOM 节点拼，不拼 innerHTML。
  function snippetNode(text) {
    const div = document.createElement("div");
    div.className = "hmeta";
    let mark = null;
    for (const part of String(text || "").split(/(<mark>|<\/mark>)/)) {
      if (part === "<mark>") {
        mark = document.createElement("mark");
        div.appendChild(mark);
      } else if (part === "</mark>") {
        mark = null;
      } else if (part) {
        (mark || div).appendChild(document.createTextNode(part));
      }
    }
    return div;
  }

  // One row per stored conversation: click to reopen, × to delete.
  // 每条历史一行：点击重开，× 删除。
  function renderHistory(entries) {
    historyEntries = Array.isArray(entries) ? entries : [];
    historyList.textContent = "";
    if (!historyEntries.length) {
      const empty = document.createElement("div");
      empty.className = "system";
      empty.textContent = historySearch.value.trim() ? L("history.noMatch") : L("history.empty");
      historyList.appendChild(empty);
    } else {
      for (const entry of historyEntries) {
        const row = document.createElement("div");
        row.className = "hrow";
        row.title = entry.preview || entry.title || "";
        const main = document.createElement("div");
        main.className = "hmain";
        const title = document.createElement("div");
        title.className = "htitle";
        title.textContent = entry.title || L("history.untitled");
        main.appendChild(title);
        if (entry.snippet) {
          main.appendChild(snippetNode(entry.snippet));
        } else {
          const meta = document.createElement("div");
          meta.className = "hmeta";
          meta.textContent = timeText(entry.updatedAt) + " · " + L("history.messages", entry.messageCount || 0);
          main.appendChild(meta);
        }
        const remove = document.createElement("button");
        remove.className = "hdel";
        remove.textContent = "×";
        remove.title = L("history.delete");
        remove.addEventListener("click", (event) => {
          event.stopPropagation();
          vscode.postMessage({ type: "historyDelete", id: entry.id });
        });
        row.addEventListener("click", () => vscode.postMessage({ type: "historyOpen", id: entry.id }));
        row.appendChild(main);
        row.appendChild(remove);
        historyList.appendChild(row);
      }
    }
    historyBox.hidden = false;
  }

  // One memory candidate: title, sentence, origin, then 确认 / 编辑 / 忽略.
  // 一条记忆候选：标题、原文、来源与三个操作。
  function renderMemories(items) {
    memoryItems = Array.isArray(items) ? items : [];
    memoryBox.textContent = "";
    if (!memoryItems.length) {
      const empty = document.createElement("div");
      empty.className = "system";
      empty.textContent = L("memory.empty");
      memoryBox.appendChild(empty);
      memoryBox.hidden = false;
      return;
    }
    for (const item of memoryItems) {
      const row = document.createElement("div");
      row.className = "mrow";
      const title = document.createElement("div");
      title.className = "mtitle";
      title.textContent = item.title || item.content || "";
      const text = document.createElement("div");
      text.className = "mtext";
      text.textContent = item.content || "";
      const meta = document.createElement("div");
      meta.className = "mmeta";
      meta.textContent = (item.source === "correction" ? L("memory.correction") : L("memory.preference"))
        + " · " + (item.category || "");
      const actions = document.createElement("div");
      actions.className = "mact";
      actions.appendChild(memoryButton(L("memory.confirm"), item, false));
      actions.appendChild(memoryButton(L("memory.edit"), item, true));
      actions.appendChild(memoryButton(L("memory.ignore"), item, null));
      row.append(title, text, meta, actions);
      memoryBox.appendChild(row);
    }
    memoryBox.hidden = false;
  }

  // approve === null means discard; true opens the inline editor.
  // approve === null 表示忽略；true 打开行内编辑。
  function memoryButton(label, item, approve) {
    const button = document.createElement("button");
    button.textContent = label;
    button.addEventListener("click", () => {
      if (approve === true) {
        startMemoryEdit(item, button.closest(".mrow"));
      } else {
        vscode.postMessage({ type: "memoryResolve", id: item.id, approve: approve === false });
      }
    });
    return button;
  }

  function startMemoryEdit(item, row) {
    row.textContent = "";
    const area = document.createElement("textarea");
    area.value = item.content || "";
    area.rows = 2;
    area.style.width = "100%";
    const actions = document.createElement("div");
    actions.className = "mact";
    const save = document.createElement("button");
    save.textContent = "保存";
    save.addEventListener("click", () => {
      const text = area.value.trim();
      if (!text) return;
      vscode.postMessage({ type: "memoryResolve", id: item.id, approve: true, content: text });
    });
    const cancel = document.createElement("button");
    cancel.textContent = "取消";
    cancel.addEventListener("click", () => renderMemories(memoryItems));
    actions.append(save, cancel);
    row.append(area, actions);
    area.focus();
  }

  // Roster rows for the toolbar selector. The active name comes from the Core;
  // an empty roster still keeps the 「不启用」 entry so the control never disappears.
  // 工具栏团队下拉：名册为空时保留「不启用」项，active 以 Core 为准。
  function renderTeams(teams, active) {
    const list = Array.isArray(teams) ? teams : [];
    teamSelect.textContent = "";
    const none = document.createElement("option");
    none.value = "";
    none.textContent = L("team.none");
    teamSelect.appendChild(none);
    for (const team of list) {
      const option = document.createElement("option");
      option.value = team.name || "";
      const count = Number(team.members || 0);
      option.textContent = count > 0 ? team.name + "（" + count + " 人）" : team.name;
      if (team.description) option.title = team.description;
      teamSelect.appendChild(option);
    }
    teamSelect.value = String(active || "");
  }

  // Blackboard rows: one line per artifact, clicking expands the body inline.
  // 黑板行：每条一行，点击在下方展开全文。
  function renderArtifacts(items) {
    artifactItems = Array.isArray(items) ? items : [];
    artifactsBox.textContent = "";
    if (!artifactItems.length) {
      const empty = document.createElement("div");
      empty.className = "system";
      empty.textContent = L("artifacts.empty");
      artifactsBox.appendChild(empty);
      return;
    }
    for (const item of artifactItems) {
      const row = document.createElement("div");
      row.className = "arow";
      const head = document.createElement("div");
      head.textContent = "[" + (item.kind || "note") + "] " + (item.title || "未命名");
      row.appendChild(head);
      if (item.authorRole) {
        const meta = document.createElement("div");
        meta.className = "ameta";
        meta.textContent = L("artifacts.author", item.authorRole);
        row.appendChild(meta);
      }
      const body = document.createElement("pre");
      body.className = "abody";
      body.textContent = item.body || "";
      body.hidden = true;
      row.addEventListener("click", () => { body.hidden = !body.hidden; });
      row.appendChild(body);
      artifactsBox.appendChild(row);
    }
  }

  send.addEventListener("click", () => {
    const text = input.value.trim();
    if (!text) return;
    input.value = "";
    autoGrow();
    vscode.postMessage({ type: "send", text });
  });
  // Enter sends, Shift+Enter adds a line, IME composition never sends.
  // Enter 发送，Shift+Enter 换行，输入法组字中不发送。
  input.addEventListener("keydown", (event) => {
    if (event.key !== "Enter" || event.shiftKey || event.isComposing || event.keyCode === 229) {
      return;
    }
    event.preventDefault();
    send.click();
  });
  input.addEventListener("input", () => autoGrow());
  function autoGrow() {
    // Grow up to about eight lines, then scroll inside the box.
    // 长高到约八行，再多就在框内滚动。
    input.style.height = "auto";
    input.style.height = Math.min(input.scrollHeight, 180) + "px";
  }
  editModeBtn.addEventListener("click", () => {
    applyEditMode(!editModeAfter);
    vscode.postMessage({ type: "editMode", afterApply: editModeAfter });
  });
  stop.addEventListener("click", () => vscode.postMessage({ type: "stop" }));
  historyBtn.addEventListener("click", () => {
    if (!historyBox.hidden) {
      historyBox.hidden = true;
      return;
    }
    historyBox.hidden = false;
    const query = historySearch.value.trim();
    historyList.textContent = L("loading");
    vscode.postMessage(query ? { type: "historySearch", query } : { type: "historyList" });
  });
  // Typing re-issues the query 300 ms after the last keystroke (same as IntelliJ).
  // 输入停 300 ms 后再发查询，与 IntelliJ 侧一致。
  historySearch.addEventListener("input", () => {
    if (historySearchTimer) clearTimeout(historySearchTimer);
    historySearchTimer = setTimeout(() => {
      const query = historySearch.value.trim();
      if (!query) {
        renderHistory(historyEntries);
        return;
      }
      vscode.postMessage({ type: "historySearch", query });
    }, 300);
  });
  memoryBtn.addEventListener("click", () => {
    if (!memoryBox.hidden) {
      memoryBox.hidden = true;
      return;
    }
    memoryBox.hidden = false;
    memoryBox.textContent = L("loading");
    vscode.postMessage({ type: "memoryList" });
  });
  newBtn.addEventListener("click", () => vscode.postMessage({ type: "newSession" }));
  artifactsBtn.addEventListener("click", () => {
    if (!artifactsBox.hidden) {
      artifactsBox.hidden = true;
      return;
    }
    artifactsBox.hidden = false;
    artifactsBox.textContent = L("loading");
    vscode.postMessage({ type: "artifacts" });
  });
  // Switching back to 「不启用」 sends an empty name, same as IntelliJ.
  // 切回「不启用」时下发空名，与 IntelliJ 一致。
  teamSelect.addEventListener("change", () => {
    vscode.postMessage({ type: "teamSelect", name: teamSelect.value || "" });
  });

  const confirmCards = new Map();
  window.addEventListener("message", (event) => {
    const message = event.data;
    switch (message.type) {
      case "append":
        flushDelta();
        if (message.role === "user") {
          block("user", L("role.user") + message.text);
          current = null;
        } else if (message.role === "assistant") {
          current = block("assistant", L("role.assistant"));
          if (message.text) current.textContent += message.text;
        } else {
          block("system", message.text);
        }
        // Every append goes through the same follow decision; none may bypass it.
        // 所有追加入口走同一条跟随判断，不允许绕过。
        followTail();
        break;
      case "replay": {
        // The host owns the transcript; rebuilding the DOM must not lose it.
        // 对话存在宿主侧，重建 DOM 不会丢内容。
        flushDelta();
        log.textContent = "";
        confirmCards.clear();
        stepRows.clear();
        current = null;
        deliveryBox = null;
        for (const entry of (message.entries || [])) {
          if (entry.role === "user") { block("user", L("role.user") + entry.text); current = null; }
          else if (entry.role === "assistant") { current = block("assistant", L("role.assistant") + entry.text); }
          else if (entry.role === "reasoning") { appendReasoning(entry.text, true); current = null; }
          else { block("system", entry.text); current = null; }
        }
        reasoningBody = null;
        for (const step of (message.steps || [])) {
          upsertStep(String(step.key || ""), String(step.text || ""), String(step.state || ""));
        }
        // A rebuilt view keeps the follow decision the user made before it was rebuilt.
        // 重建的视图沿用用户在重建前做出的跟随决定。
        lastLogTop = log.scrollTop;
        if (followLatest) scrollToTail();
        else renderJump();
        break;
      }
      case "reset":
        flushDelta();
        log.textContent = "";
        confirmCards.clear();
        stepRows.clear();
        askCards.forEach(card => card.remove());
        askCards.clear();
        reasoningBody = null;
        current = null;
        deliveryBox = null;
        todoItems = [];
        todosCollapsed = false;
        changeRows = [];
        renderTodos();
        renderChanges();
        historyBox.hidden = true;
        memoryBox.hidden = true;
        artifactsBox.hidden = true;
        // A different conversation starts at its tail with no badge from the previous one.
        // 换到另一个会话：从尾部开始，不带着上一个会话的角标。
        followLatest = true;
        pendingNew = 0;
        lastLogTop = 0;
        renderJump();
        break;
      case "history":
        renderHistory(message.entries);
        break;
      case "historySearch":
        renderHistory(message.entries);
        break;
      case "memory":
        renderMemories(message.items);
        break;
      case "teams":
        renderTeams(message.teams, message.active);
        break;
      case "artifacts":
        renderArtifacts(message.items);
        break;
      case "delta":
        // Coalesce streaming tokens into one 40 ms frame, like the IntelliJ transcript.
        // 流式 token 按 40 ms 合批，与 IntelliJ 侧一致。
        if (!deltaTimer) {
          deltaTimer = setTimeout(flushDelta, 40);
        }
        pendingDelta += message.text;
        break;
      case "end":
        flushDelta();
        current = null;
        break;
      case "changes":
        changeRows = Array.isArray(message.rows) ? message.rows : [];
        changeCanAct = message.canAct !== false;
        changeLock = String(message.lock || "");
        renderChanges();
        break;
      case "delivery":
        renderDelivery(message);
        break;
      case "changesBusy":
        changeBusy = !!message.value;
        renderChanges();
        break;
      case "editMode":
        applyEditMode(message.afterApply);
        break;
      case "step":
        upsertStep(String(message.key || ""), String(message.text || ""), String(message.state || ""));
        break;
      case "reasoning":
        appendReasoning(String(message.text || ""), message.fresh === true);
        break;
      case "reasoningEnd":
        reasoningBody = null;
        break;
      case "ask":
        renderAsk(message);
        break;
      case "askWithdraw":
        dropAsk(String(message.askId || ""));
        break;
      case "status":
        status.textContent = message.text;
        break;
      case "draft":
        // Only an empty box takes the draft back: text typed during the failed request wins.
        // 只把草稿放回空输入框：失败期间用户重新输入的内容优先。
        if (!input.value.trim() && message.text) {
          input.value = message.text;
          autoGrow();
          input.focus();
        }
        break;
      case "todos": {
        todoItems = Array.isArray(message.todos) ? message.todos : [];
        // Fold away once everything is finished, same as the IntelliJ strip.
        // 全部完成后自动折叠，与 IntelliJ 侧一致。
        todosCollapsed = todoItems.length > 0 && todoItems.every(todoDone);
        renderTodos();
        break;
      }
      case "busy":
        send.disabled = !!message.value;
        stop.disabled = !message.value;
        // The ledger buttons follow the same busy flag (Diff stays open).
        // 账本按钮跟随同一个忙态；Diff 不受影响。
        changeBusy = !!message.value;
        renderChanges();
        // Switching teams mid-turn would race the Core's roster snapshot.
        // 一轮进行中不允许换团队，避免与 Core 的名册快照打架。
        teamSelect.disabled = !!message.value;
        break;
      case "confirmWithdraw": {
        const card = confirmCards.get(message.id);
        if (!card) break;
        // A withdrawn card stays behind as a compact record: no decision was made, and the
        // buttons go inert so a click that arrives late cannot answer a dead request.
        // 撤回的卡留下一条精简记录：从未作出决定；按钮失效，迟到的点击不能答复已作废的请求。
        if (card.dataset.decided !== "1") {
          card.dataset.decided = "1";
          card.querySelectorAll("button").forEach((button) => { button.disabled = true; });
          const verdict = document.createElement("div");
          verdict.className = "cverdict";
          verdict.textContent = L("confirm.withdrawn");
          card.appendChild(verdict);
        }
        confirmCards.delete(message.id);
        break;
      }
      case "confirmAck": {
        const card = confirmCards.get(message.id);
        const verdict = card && card.querySelector(".cverdict");
        if (verdict && message.approved) verdict.textContent = L("confirm.allowed");
        break;
      }
      case "confirm": {
        if (confirmCards.has(message.id)) break;
        const card = document.createElement("div");
        card.className = "confirm";
        card.setAttribute("role", "group");
        // The visible title names the group; repeating it as aria-label makes a screen reader
        // announce the same sentence twice.
        // 可见标题已经是这个分组的名字；再设同文 aria-label 会被读两遍。
        // The title separates the team pre-review card from MCP confirmations.
        // 标题用来区分团队预审卡与 MCP 确认卡。
        if (message.title) {
          const head = document.createElement("div");
          head.className = "ctitle";
          head.textContent = message.title;
          card.appendChild(head);
        }
        const detail = document.createElement("div");
        detail.className = "cdetail";
        detail.textContent = message.detail || L("confirm.default");
        card.appendChild(detail);
        // Full arguments stay available behind one expansion; the summary never replaces them.
        // 完整参数保留在一个可展开区里，摘要不替代全文。
        if (message.args) {
          const box = document.createElement("details");
          box.className = "cargs";
          const head = document.createElement("summary");
          head.textContent = L("confirm.args");
          box.appendChild(head);
          const pre = document.createElement("pre");
          pre.textContent = String(message.args);
          box.appendChild(pre);
          card.appendChild(box);
        }
        // Neither button is focused when the card lands: Enter aimed at the composer must not
        // approve anything. The allow button states exactly what is being allowed.
        // 卡片落地时两个按钮都不获得焦点：发给输入框的 Enter 不会变成批准。
        // 允许按钮写明到底允许了什么。
        const yes = document.createElement("button");
        yes.textContent = message.allow || L("confirm.allow");
        const no = document.createElement("button");
        no.textContent = L("confirm.deny");
        const decide = (approved) => {
          // decided cards are inert: a late double click cannot send a second answer.
          // 已决定的卡不再响应：迟到的双击不会发出第二个答复。
          if (card.dataset.decided === "1") return;
          card.dataset.decided = "1";
          yes.disabled = true;
          no.disabled = true;
          const verdict = document.createElement("div");
          verdict.className = "cverdict";
          verdict.textContent = approved ? L("confirm.submitting") : L("confirm.denied");
          card.appendChild(verdict);
          vscode.postMessage({ type: "confirm", id: message.id, approved });
        };
        yes.addEventListener("click", () => decide(true));
        no.addEventListener("click", () => decide(false));
        card.appendChild(yes);
        card.appendChild(no);
        confirmCards.set(message.id, card);
        log.appendChild(card);
        followTail();
        break;
      }
      default:
        break;
    }
  });

  // Ask the host for the full view model: a rebuilt webview must not come back empty.
  // 向宿主索要完整状态：视图重建后不会是一片空白。
  applyEditMode(true);
  vscode.postMessage({ type: "ready" });
</script>
</body>
</html>`;
  }
}
