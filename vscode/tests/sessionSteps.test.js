// Step rows and the after-apply write gate: the two places where the VS Code shell must
// read exactly like the IntelliJ timeline and stop prompting only when the ledger can undo.
// 步骤行与写后审阅门控：前者要与 IntelliJ 时间线同文案，后者只在账本能撤销时才跳过预览。
const test = require("node:test");
const assert = require("node:assert/strict");
const Module = require("node:module");
const load = Module._load;
Module._load = function(name, ...args) {
  if (name === "vscode") {
    return {
      window: { showWarningMessage: async () => "删除" },
      workspace: { getConfiguration: () => ({ update: async () => {} }) },
      ConfigurationTarget: { Global: 1, Workspace: 2 },
    };
  }
  return load.call(this, name, ...args);
};
const { CoreSession } = require("../out/session");
const { ToolRunner } = require("../out/tools");
Module._load = load;

function harness(sendState = "running") {
  const steps = [], asks = [], withdrawals = [], reasoning = [], frames = [], statuses = [], deliveries = [];
  const confirms = [], confirmWithdrawals = [], acks = [];
  const session = Object.create(CoreSession.prototype);
  Object.assign(session, {
    connection: { isAlive: () => true, request: async (method, params) => { frames.push({ method, params }); return { ok: true }; } },
    sessionId: "s", sendState, currentTaskId: "task", disposed: false, earlyEvents: [],
    pendingConfirms: new Map(), pendingAsks: new Set(), stepSeq: 0, toolTraces: new Map(),
    // A finished turn refreshes the ledger; the step tests do not need that request.
    // 结束一轮会刷新账本；步骤测试不需要真的发请求。
    refreshChanges: async () => undefined,
    panel: {
      setStep: (key, text, state) => steps.push({ key, text, state }),
      appendReasoning: text => reasoning.push(text),
      showAsk: (askId, questions) => asks.push({ askId, questions }),
      withdrawAsk: askId => withdrawals.push(askId),
      setStatus: text => statuses.push(text),
      appendSystem: () => {},
      finishMessage: () => {},
      setBusy: () => {},
      showDelivery: (card, evidence) => deliveries.push({ kind: "show", card, evidence }),
      updateDelivery: (card, evidence) => deliveries.push({ kind: "update", card, evidence }),
      showConfirm: (id, title, detail, allow, args) => confirms.push({ id, title, detail, allow, args }),
      withdrawConfirm: id => confirmWithdrawals.push(id),
      ackConfirm: (id, approved) => acks.push({ id, approved }),
    },
  });
  return { session, steps, asks, withdrawals, reasoning, frames, statuses, deliveries,
    confirms, confirmWithdrawals, acks };
}

function notify(session, method, params) {
  session.onNotification({ method, params: { taskId: "task", ...params } });
}

test("开始、进度、结束共用同一个步骤键与首行标签", () => {
  const h = harness();
  notify(h.session, "chat/toolStart", {
    invocationId: "inv1", toolName: "read_file", args: { path: "src/App.java" },
  });
  assert.equal(h.steps.length, 1);
  assert.equal(h.steps[0].key, "inv1");
  assert.equal(h.steps[0].state, "running");
  assert.equal(h.steps[0].text, "read_file · src/App.java · 执行中");

  notify(h.session, "chat/toolProgress", { invocationId: "inv1", stage: "awaiting_approval" });
  assert.equal(h.steps[1].key, "inv1");
  assert.equal(h.steps[1].text, "read_file · src/App.java · 等待确认");

  notify(h.session, "chat/toolEnd", {
    invocationId: "inv1", toolName: "read_file", state: "succeeded", ok: true, summary: "读取 3 行",
  });
  const last = h.steps.at(-1);
  assert.equal(last.key, "inv1");
  assert.equal(last.state, "succeeded");
  // 结束事件不带 args，标签必须沿用开始时的参数摘要。
  assert.match(last.text, /^read_file · src\/App\.java · \d+\.\ds · 读取 3 行 · 完成$/);
});

test("失败的结束行保留错误码，结果未知单独措辞", () => {
  const h = harness();
  notify(h.session, "chat/toolStart", { invocationId: "inv2", toolName: "run_command", args: { command: "npm test" } });
  notify(h.session, "chat/toolEnd", {
    invocationId: "inv2", toolName: "run_command", state: "failed", ok: false,
    summary: "退出码 1", errorCode: "COMMAND_FAILED",
  });
  assert.equal(h.steps.at(-1).state, "failed");
  assert.match(h.steps.at(-1).text, /run_command · npm test · .+ · 退出码 1 · COMMAND_FAILED · 失败$/);

  notify(h.session, "chat/toolStart", { invocationId: "inv3", toolName: "write_file", args: { path: "a.txt" } });
  notify(h.session, "chat/toolEnd", { invocationId: "inv3", toolName: "write_file", state: "unknown", ok: false });
  assert.match(h.steps.at(-1).text, /^write_file · a\.txt · \d+\.\ds · 结果未知$/);
});

test("没有调用 id 时开始行用本地键，无处归属的进度被丢弃", () => {
  const h = harness();
  notify(h.session, "chat/toolStart", { toolName: "list_dir", args: { path: "." } });
  assert.equal(h.steps[0].key, "call:1");
  notify(h.session, "chat/toolProgress", { stage: "running" });
  assert.equal(h.steps.length, 1);
});

test("任务收尾把仍未结束的调用标为结果未知，而不是已取消", () => {
  const h = harness();
  notify(h.session, "chat/toolStart", { invocationId: "inv4", toolName: "write_file", args: { path: "b.txt" } });
  // 没有 toolEnd 只证明没收到回音：副作用可能已落盘，所以不能断言“已取消”。
  assert.equal(h.session.settleTools(), 1);
  const last = h.steps.at(-1);
  assert.equal(last.key, "inv4");
  assert.equal(last.state, "unknown");
  assert.equal(last.text, "write_file · b.txt · 结果未知");
  assert.equal(h.session.toolTraces.size, 0);
});

test("缺字段的收尾写明未提供，不会显示就绪；有未决调用时写明未知", () => {
  const dirty = harness();
  notify(dirty.session, "chat/toolStart", { invocationId: "inv5", toolName: "write_file", args: { path: "c.txt" } });
  notify(dirty.session, "chat/finish", {});
  assert.equal(dirty.statuses.at(-1), "本轮已结束，1 项调用结果未知，未自动重试");
  assert.equal(dirty.session.sendState, "idle");

  const clean = harness();
  notify(clean.session, "chat/finish", {});
  assert.equal(clean.statuses.at(-1), "本轮已结束，执行结果未提供");
});

test("结束事件挂三维交付卡，账本晚到只改写同一张", () => {
  const h = harness();
  const keys = row => row.segments.map(segment => segment.key);
  notify(h.session, "chat/finish", {
    outcome: "completed", verification: "unverified", handoff: {}, unresolved: [],
  });
  assert.equal(h.deliveries.length, 1);
  assert.equal(h.deliveries[0].kind, "show");
  assert.deepEqual(keys(h.deliveries[0].card.execution), ["delivery.exec.completed"]);
  assert.deepEqual(keys(h.deliveries[0].card.verification), ["delivery.verify.none"]);
  // The ledger has not landed yet: "not read" is not "no changes".
  // 账本还没到：尚未读取不等于没有变更。
  assert.deepEqual(keys(h.deliveries[0].card.review), ["delivery.review.unknown"]);

  h.session.summary = { revision: 1, changeSets: [], changes: [{ status: "kept" }] };
  h.session.refreshDelivery();
  assert.equal(h.deliveries.length, 2);
  assert.equal(h.deliveries[1].kind, "update");
  assert.deepEqual(keys(h.deliveries[1].card.review), ["delivery.review.kept"]);
});

test("写后审阅只在 Core 声明账本能力时跳过写入预览，删除始终确认", () => {
  const runner = new ToolRunner("/project", "/data");
  runner.setEditReview(true, false);
  assert.equal(runner.skipPreview("write_file"), false);
  runner.setEditReview(true, true);
  assert.equal(runner.skipPreview("write_file"), true);
  assert.equal(runner.skipPreview("edit_file"), true);
  assert.equal(runner.skipPreview("delete_file"), false);
  assert.equal(runner.skipPreview("revert_file"), false);
  // 切回写入前预览后，即使能力齐备也恢复逐次确认。
  runner.setEditReview(false, true);
  assert.equal(runner.skipPreview("write_file"), false);
});

test("思考通道单独送进折叠区，不与正文混在一起", () => {
  const h = harness();
  notify(h.session, "chat/reasoning", { delta: "先看调用链" });
  notify(h.session, "chat/reasoning", { delta: "再定位写入口" });
  assert.deepEqual(h.reasoning, ["先看调用链", "再定位写入口"]);
});

test("提问卡按原题归一化，提交后回传 ask/userAnswer", () => {
  const h = harness();
  notify(h.session, "ask/user", { askId: "a1", questions: [{
    header: "范围", question: "改哪一层？",
    options: [{ label: "调度", description: "Core" }, { label: "界面", description: "Shell" }],
    multiSelect: true, allowCustom: false,
  }, { question: "补充说明？" }] });
  assert.equal(h.asks.length, 1);
  assert.equal(h.asks[0].askId, "a1");
  assert.deepEqual(h.asks[0].questions[0].options, [
    { label: "调度", description: "Core" }, { label: "界面", description: "Shell" },
  ]);
  assert.equal(h.asks[0].questions[0].multiSelect, true);
  assert.equal(h.asks[0].questions[0].allowCustom, false);
  assert.equal(h.asks[0].questions[1].allowCustom, true);
  assert.equal(h.session.pendingAsks.has("a1"), true);

  h.session.answerAsk("a1", [{ index: 0, picked: ["调度"], custom: "" }], false);
  assert.equal(h.session.pendingAsks.size, 0);
  assert.deepEqual(h.frames.map(frame => frame.method), ["ask/userAnswer"]);
  assert.deepEqual(h.frames[0].params.answers, [{ index: 0, picked: ["调度"], custom: "" }]);
  assert.equal(h.frames[0].params.skipped, false);
});

test("Core 超时收起提问卡，迟到回答不再发送", () => {
  const h = harness();
  notify(h.session, "ask/user", { askId: "a2", questions: [{ question: "继续吗？" }] });
  h.session.onNotification({ method: "ask/withdraw", params: { askId: "a2" } });
  assert.deepEqual(h.withdrawals, ["a2"]);
  assert.equal(h.session.pendingAsks.size, 0);
  h.session.answerAsk("a2", [], false);
  assert.equal(h.frames.length, 0);
});

test("停止中的提问直接跳过，不让 Core 等待超时", () => {
  const h = harness("stopping");
  notify(h.session, "ask/user", { askId: "a3", questions: [{ question: "继续吗？" }] });
  assert.equal(h.asks.length, 0);
  assert.deepEqual(h.frames.map(frame => frame.method), ["ask/userAnswer"]);
  assert.equal(h.frames[0].params.skipped, true);
});

test("结束一轮会收起未回答的提问卡", () => {
  const h = harness();
  notify(h.session, "ask/user", { askId: "a4", questions: [{ question: "继续吗？" }] });
  h.session.withdrawAsks(false);
  assert.deepEqual(h.withdrawals, ["a4"]);
  assert.equal(h.session.pendingAsks.size, 0);
  assert.equal(h.frames.length, 0);
});

// The confirmation card must state who asks and what is at stake, and it must never clip the
// payload it is asking about: the full JSON goes behind one expansion.
// 确认卡说明谁在请求、允许的后果，且绝不把待批准的内容截断：完整 JSON 放进可展开区。
test("MCP 确认卡给出完整参数与范围化允许文案", () => {
  const h = harness();
  const args = { path: "dir/" + "a".repeat(400), mode: "recursive" };
  notify(h.session, "agent/confirm", {
    confirmId: "c1", kind: "mcp", server: "fs", tool: "delete_path", args,
  });
  assert.equal(h.confirms.length, 1);
  const card = h.confirms[0];
  assert.equal(card.title, "确认 MCP 工具调用");
  assert.equal(card.allow, "允许本次调用");
  assert.equal(card.detail,
    "MCP 服务「fs」请求调用工具「delete_path」。允许后本次调用立即执行，可能改动文件且无法自动撤销；参数可展开看全文。");
  assert.equal(card.args, JSON.stringify(args, null, 2));
  assert.equal(h.session.pendingConfirms.has("c1"), true);

  // A duplicate notification for the same id must not stack a second card.
  // 同一 id 的重复通知不得叠出第二张卡。
  notify(h.session, "agent/confirm", { confirmId: "c1", kind: "mcp", server: "fs", tool: "delete_path", args });
  assert.equal(h.confirms.length, 1);
});

// One pre-review card per phase: the scope line comes first, then plan, files and first diff.
// 每个阶段一张预审卡：先写范围，再列计划、涉及文件与首个改动。
test("预审卡先写阶段范围，再列计划/文件/首个改动", () => {
  const h = harness();
  notify(h.session, "agent/confirm", {
    confirmId: "c2", kind: "preapprove",
    plan: "先改调度，再补测试", files: ["core/a.py", "core/b.py"], firstDiff: "-old\n+new",
  });
  const card = h.confirms[0];
  assert.equal(card.title, "团队预审");
  assert.equal(card.allow, "允许本阶段写入");
  assert.equal(card.detail, [
    "团队准备进入开发阶段。允许后本阶段内写文件与命令自动执行；删除文件与危险命令仍会单独确认，改动无法自动撤销。",
    "实现计划\n先改调度，再补测试",
    "涉及文件\n- core/a.py\n- core/b.py",
    "首个改动\n-old\n+new",
  ].join("\n\n"));
  assert.equal(card.args, undefined);
  assert.equal(h.statuses.at(-1), "等待预审确认：允许后本阶段写入自动执行");
});

// An empty pre-review still says so instead of rendering a blank card.
// 空预审也要明说没有计划，不能留一张空白卡。
test("空预审卡明确写出未提供计划与 diff", () => {
  const h = harness();
  notify(h.session, "agent/confirm", { confirmId: "c3", kind: "preapprove", files: [] });
  assert.equal(h.confirms[0].detail,
    "团队准备进入开发阶段。允许后本阶段内写文件与命令自动执行；删除文件与危险命令仍会单独确认，改动无法自动撤销。"
    + "\n\n（未提供计划与 diff）");
});

// Answering sends the decision once; the card leaves "submitting" only after the Core replies,
// and a reply that arrives after withdrawal is never sent.
// 答复只发一次；只有 Core 回执后卡片才离开「提交中」，撤回后的迟到答复不再发送。
test("答复确认后回传 confirmResult 并回执卡片，撤回后的迟到答复被丢弃", async () => {
  const h = harness();
  notify(h.session, "agent/confirm", { confirmId: "c4", kind: "mcp", server: "fs", tool: "read", args: {} });
  h.session.replyConfirm("c4", true);
  await new Promise(done => setTimeout(done, 0));
  assert.deepEqual(h.frames.map(frame => frame.method), ["agent/confirmResult"]);
  assert.deepEqual(h.frames[0].params, { confirmId: "c4", approved: true });
  assert.deepEqual(h.acks, [{ id: "c4", approved: true }]);

  // Withdrawn by the Core: the pending id is gone, so a late click cannot answer.
  // Core 已撤回：待确认 id 已清，迟到的点击不能再答复。
  h.session.pendingConfirms.delete("c4");
  h.session.replyConfirm("c4", false);
  await new Promise(done => setTimeout(done, 0));
  assert.equal(h.frames.length, 1);
});
