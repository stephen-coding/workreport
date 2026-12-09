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
  if (name === "./tools") { return { ToolRunner: class {} }; }
  return load.call(this, name, ...args);
};
const { CoreSession } = require("../out/session");
const { t } = require("../out/strings");
Module._load = load;
const tick = () => new Promise(resolve => setImmediate(resolve));
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; };
function harness(options = {}) {
  const frames = [], notices = [], states = [], gates = [], statuses = [], drafts = [];
  const session = Object.create(CoreSession.prototype);
  let alive = true;
  const connection = { isAlive: () => alive, coreHello: async () => ({ capabilities: options.legacy ? [] : ["change-review-v1"] }),
    notify: (method, params) => frames.push({ method, params }),
    request: async (method, params) => {
      frames.push({ method, params });
      if (options.request) { return options.request(method, params); }
      if (method === "changes/snapshot") { return { ok: true, result: { received: true, complete: params.last, revision: params.revision } }; }
      return { ok: true, result: { taskId: "task", sessions: [] } };
    } };
  const value = { revision: 7, changeSets: [], changes: [] };
  Object.assign(session, { connection, sessionId: "s", sendState: "idle", sendEpoch: 0, disposed: false, earlyEvents: [],
    pendingConfirms: new Map(), pendingAsks: new Set(), reviewSyncs: new WeakMap(), projectRoot: "/test", currentTaskId: null,
    ensureStarted: async () => {}, connected: async () => connection,
    toolRunner: { reviewSummary: options.source ?? (async () => value), hasPending: () => false, cancel: () => {},
      setEditReview: () => {}, changeDiff: async () => ({}), reviewChanges: async () => ({ succeeded: 0, conflicts: 0, failed: 0, items: [] }) },
    panel: { appendSystem: text => notices.push(text), setBusy: busy => states.push(busy), appendUser: () => {}, setStatus: text => statuses.push(text),
      finishMessage: () => {}, withdrawConfirm: () => {}, showHistory: () => {},
      // A failed start must hand the message back instead of dropping it.
      // 启动失败要把消息交回输入框，而不是丢掉。
      restoreDraft: text => drafts.push(text),
      setChanges: (summary, canAct, lock) => gates.push({ canAct, lock }),
      setChangeGate: (canAct, lock) => gates.push({ canAct, lock }),
      setChangeBusy: () => {}, setEditMode: () => {}, setStep: () => {},
      showAsk: () => {}, withdrawAsk: () => {}, appendReasoning: () => {} },
  });
  return { session, connection, frames, notices, states, gates, statuses, drafts, value,
    disconnect: () => { alive = false; } };
}

test("真实会话发送先同步摘要，启动携带已确认版本", async () => {
  const h = harness(); await h.session.send("继续");
  assert.deepEqual(h.frames.map(f => f.method), ["changes/snapshot", "chat/start"]);
  assert.equal(h.frames[1].params.reviewRevision, 7); assert.equal(h.session.sendState, "running");
});

test("摘要失败阻止聊天启动并恢复发送按钮", async () => {
  const h = harness({ source: async () => { throw new Error("损坏账本"); } }); await h.session.send("继续");
  assert.equal(h.frames.length, 0); assert.equal(h.session.sendState, "idle"); assert.equal(h.states.at(-1), false);
  assert.ok(h.notices.some(text => text.includes("损坏账本")));
  // Nothing was sent, so the draft goes back to the input box.
  // 什么都没发出去，草稿要交回输入框。
  assert.equal(h.drafts.at(-1), "继续");
});

test("chat/start 失败时草稿交回输入框，成功后不再交回", async () => {
  const failed = harness({ request: (method, params) => method === "chat/start"
    ? { ok: false, error: { message: "Core 忙" } }
    : { ok: true, result: { received: true, complete: params.last, revision: params.revision } } });
  await failed.session.send("继续");
  assert.equal(failed.session.sendState, "idle");
  assert.equal(failed.drafts.at(-1), "继续");

  const ok = harness();
  await ok.session.send("继续");
  assert.equal(ok.session.sendState, "running");
  assert.equal(ok.drafts.length, 0);
});

test("摘要核对期间停止或断连后不发送迟到 chat/start", async () => {
  for (const mode of ["stop", "disconnect", "replace"]) {
    const held = deferred(), h = harness({ source: () => held.promise });
    const sending = h.session.send("继续"); await tick();
    if (mode === "stop") { h.session.stop(); }
    else if (mode === "disconnect") { h.disconnect(); }
    else { h.session.connection = {}; }
    held.resolve(h.value); await sending;
    assert.ok(!h.frames.some(f => f.method === "chat/start")); assert.equal(h.session.sendState, "idle");
  }
});

test("旧 Core 不发送未知摘要请求，仍从本地账本取得版本", async () => {
  const h = harness({ legacy: true }); await h.session.send("继续");
  assert.deepEqual(h.frames.map(f => f.method), ["chat/start"]); assert.equal(h.frames[0].params.reviewRevision, 7);
});

test("当前任务忙态、待核对变更与损坏账本都阻止历史删除", async () => {
  for (const mode of ["busy", "pending", "conflict", "prepared", "recovery_conflict", "corrupt"]) {
    const h = harness();
    if (mode === "busy") { h.session.sendState = "starting"; }
    else if (mode === "corrupt") { h.session.toolRunner.reviewSummary = async () => { throw new Error("损坏账本"); }; }
    else { h.value.changes.push({ id: "c", status: mode }); }
    await h.session.deleteSession("s");
    assert.ok(!h.frames.some(f => f.method === "session/delete")); assert.equal(h.notices.length, 1);
  }
});

test("同步期间开始新任务时再次检查忙态，不删除正在运行的会话", async () => {
  const held = deferred(), h = harness({ source: () => held.promise });
  const deleting = h.session.deleteSession("s"); await tick(); h.session.sendState = "starting";
  held.resolve(h.value); await deleting;
  assert.ok(!h.frames.some(f => f.method === "session/delete"));
});

// The strip must never show a dead Keep/Undo without saying why; the reason is one rule shared
// with the IntelliJ ledger gate, not a second copy of the conditions.
// 变更条不能出现没有原因的死按钮；原因与 IntelliJ 的账本门是同一条规则，不是另一套条件。
test("账本动作在执行、停止、待核对与提交审阅期间关闭并写明原因", async () => {
  const cases = [
    ["starting", "changes.locked.starting"],
    ["running", "changes.locked.running"],
    ["stopping", "changes.locked.stopping"],
  ];
  for (const [state, key] of cases) {
    const h = harness(); h.session.sendState = state;
    await h.session.refreshChanges();
    assert.deepEqual(h.gates.at(-1), { canAct: false, lock: t(key) }, state);
  }

  const deciding = harness();
  deciding.session.reviewPending = true;
  await deciding.session.refreshChanges();
  assert.deepEqual(deciding.gates.at(-1), { canAct: false, lock: t("changes.locked.deciding") });

  const pendingCall = harness();
  pendingCall.session.toolRunner.hasPending = () => true;
  await pendingCall.session.refreshChanges();
  assert.deepEqual(pendingCall.gates.at(-1), { canAct: false, lock: t("changes.locked.pending") });

  const idle = harness();
  await idle.session.refreshChanges();
  assert.deepEqual(idle.gates.at(-1), { canAct: true, lock: "" });
});

test("运行期提交账本动作不再到达 Core，而是说明原因", async () => {
  const h = harness();
  let called = false;
  h.session.toolRunner.reviewChanges = async () => { called = true; return { succeeded: 0, conflicts: 0, failed: 0, items: [] }; };
  h.session.sendState = "running";
  await h.session.reviewChange("keep", "c1");
  assert.equal(called, false);
  assert.equal(h.statuses.at(-1), t("changes.locked.running"));
});
