const test = require("node:test");
const assert = require("node:assert/strict");
const { ToolContext, ToolExecutions, ToolFailure } = require("../out/toolExecution");

function gate() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}
const tick = () => new Promise(resolve => setImmediate(resolve));
const request = (id, overrides = {}) => ({ invocationId: id, toolCallId: "call_0", taskId: "t",
  sessionId: "s", agentId: "a", toolName: "edit_file", permission: "auto", params: {}, ...overrides });
function harness() {
  const queue = new ToolExecutions();
  const connection = {};
  const frames = [];
  const send = (method, params) => frames.push({ method, ...params });
  const invoke = (call, operation, owner = connection) => queue.invoke(call, owner, send, operation);
  const results = () => frames.filter(frame => frame.method === "tool/result");
  return { queue, connection, frames, send, invoke, results };
}

test("副作用 FIFO 排序，只读不被确认阻塞", { timeout: 5000 }, async () => {
  const h = harness(), release = gate(), entered = gate(), order = [];
  const a = h.invoke(request("a"), async context => {
    await context.approval(async () => { entered.resolve(); await release.promise; return true; });
    context.running(); order.push("a"); return "a";
  });
  await entered.promise;
  const b = h.invoke(request("b"), async () => { order.push("b"); return "b"; });
  const c = h.invoke(request("c"), async () => { order.push("c"); return "c"; });
  await h.invoke(request("r", { toolName: "read_file" }), async context => {
    assert.equal(context.stage, "running"); return "r";
  });
  assert.deepEqual(order, []);
  release.resolve(); await Promise.all([a, b, c]);
  assert.deepEqual(order, ["a", "b", "c"]);
  assert.equal(h.results().length, 4);
});

test("本地审阅与模型副作用共用 FIFO，本地异常不阻断后续任务", async () => {
  const h = harness(), entered = gate(), release = gate(), order = [];
  const first = h.invoke(request("first"), async () => { entered.resolve(); await release.promise; order.push("first"); return "ok"; });
  await entered.promise; assert.equal(h.queue.hasPending("s"), true); assert.equal(h.queue.hasPending("other"), false);
  const local = h.queue.enqueueLocal(async () => { order.push("review"); throw new Error("模拟失败"); });
  const failed = assert.rejects(local, /模拟失败/);
  const last = h.invoke(request("last"), async () => { order.push("last"); return "ok"; });
  await tick(); assert.deepEqual(order, []);
  release.resolve(); await Promise.all([first, failed, last]);
  assert.deepEqual(order, ["first", "review", "last"]); assert.equal(h.queue.hasPending("s"), false);
});

test("关闭项目撤销等待中的本地审阅，运行工具收尾前仍为忙态", async () => {
  const h = harness(), entered = gate(), release = gate();
  const first = h.invoke(request("first"), async () => { entered.resolve(); await release.promise; return "ok"; });
  await entered.promise;
  const local = h.queue.enqueueLocal(async () => assert.fail("关闭后不得执行"));
  h.queue.close(); assert.equal(h.queue.isClosed, true); assert.equal(h.queue.hasPending("s"), true);
  release.resolve(); await first; await assert.rejects(local, { code: "PROJECT_CLOSED" });
  assert.equal(h.queue.hasPending("s"), false);
  await assert.rejects(h.queue.enqueueLocal(async () => assert.fail()), { code: "PROJECT_CLOSED" });
  await h.invoke(request("late"), async () => assert.fail(), {});
  assert.equal(h.results().at(-1).state, "not_executed");
});

test("重复 ID 和等价参数只执行一次，完成后仍复用结果", async () => {
  const h = harness(), release = gate();
  let count = 0;
  const original = request("a", { params: { x: 1, y: { a: 2, b: 3 } } });
  const a = h.invoke(original, async () => { count++; await release.promise; return "written"; });
  const b = h.invoke(request("a", { params: { y: { b: 3, a: 2 }, x: 1 } }), async () => assert.fail());
  release.resolve(); await Promise.all([a, b]);
  await h.invoke(original, async () => assert.fail());
  assert.equal(count, 1);
  assert.deepEqual(h.results().map(result => result.result), ["written", "written", "written"]);
  await h.invoke(request("a", { params: { x: 2 } }), async () => assert.fail());
  assert.equal(h.results().at(-1).errorCode, "PROTOCOL_ERROR");
});

test("取消排队项立即回传且不执行", async () => {
  const h = harness(), release = gate(), entered = gate();
  const first = h.invoke(request("a"), async () => { entered.resolve(); await release.promise; return "a"; });
  await entered.promise;
  const second = h.invoke(request("b"), async () => assert.fail());
  h.queue.cancel(h.connection, "t", "b");
  await second;
  assert.equal(h.results()[0].state, "not_executed");
  release.resolve(); await first;
});

test("取消确认会撤回提示，之后不能落盘", async () => {
  const h = harness(), entered = gate();
  let closed = false;
  const pending = h.invoke(request("a"), async context => {
    await context.approval(signal => new Promise(resolve => {
      signal.addEventListener("abort", () => { closed = true; resolve(false); }, { once: true });
      entered.resolve();
    }));
    assert.fail("撤回确认后不可执行");
  });
  await entered.promise;
  h.queue.cancel(h.connection, "t"); h.queue.cancel(h.connection, "t"); await pending;
  assert.equal(closed, true);
  assert.equal(h.results()[0].state, "not_executed");
  await h.invoke(request("late"), async () => assert.fail());
  assert.equal(h.results().at(-1).errorCode, "CANCELLED");
});

test("已提交操作不被迟到取消改报未执行", async () => {
  const h = harness();
  await h.invoke(request("a"), async context => {
    context.running(); context.committed = true;
    h.queue.cancel(h.connection, "t"); return "committed";
  });
  assert.equal(h.results()[0].state, "succeeded");
});

test("已提交后核对异常为 unknown，命令停止为 cancelled", async () => {
  const h = harness();
  await h.invoke(request("a"), async context => {
    context.committed = true; throw new Error("核对失败");
  });
  assert.equal(h.results()[0].state, "unknown");
  await h.invoke(request("b"), async () => { throw new ToolFailure("CANCELLED", "已停止", "cancelled"); });
  assert.equal(h.results()[1].state, "cancelled");
});

test("断连撤销旧连接排队项，新连接同 ID 不串结果且仍等旧操作收尾", async () => {
  const h = harness(), release = gate(), entered = gate();
  const first = h.invoke(request("a"), async () => { entered.resolve(); await release.promise; return "old"; });
  await entered.promise;
  const pending = h.invoke(request("b"), async () => assert.fail());
  h.queue.disconnect(h.connection);
  await pending;
  let ran = false;
  const next = h.invoke(request("a"), async () => { ran = true; return "new"; }, {});
  await tick(); assert.equal(ran, false);
  release.resolve(); await Promise.all([first, next]);
  assert.equal(h.results().at(-1).result, "new");
  await h.invoke(request("late"), async () => assert.fail());
  assert.equal(h.results().at(-1).state, "not_executed");
});

test("拒绝权限和缺失 ID 不执行", async () => {
  const h = harness();
  await h.invoke(request("a", { permission: "deny" }), async () => assert.fail());
  await h.invoke({}, async () => assert.fail());
  assert.deepEqual(h.results().map(result => result.errorCode), ["PERMISSION_DENIED", "PROTOCOL_ERROR"]);
});

test("独立后续任务不会被先前异常毒化队列", async () => {
  const h = harness();
  await h.invoke(request("a"), async () => { throw new Error("模拟失败"); });
  await h.invoke(request("b", { taskId: "other" }), async () => "ok");
  assert.deepEqual(h.results().map(result => result.state), ["failed", "succeeded"]);
});

test("排队后参数修改不改变执行内容或身份", async () => {
  const h = harness(), release = gate(), entered = gate();
  const first = h.invoke(request("first"), async () => { entered.resolve(); await release.promise; return "ok"; });
  await entered.promise;
  const call = request("second", { params: { path: "original", nested: { value: 1 } } });
  const second = h.invoke(call, async context => {
    assert.equal(context.request.params.path, "original");
    assert.equal(context.request.params.nested.value, 1);
    assert.equal(context.request.taskId, "t");
    return "ok";
  });
  call.params.path = "changed"; call.params.nested.value = 2; call.taskId = "other";
  release.resolve(); await Promise.all([first, second]);
  assert.equal(h.results().at(-1).state, "succeeded");
});

test("同阶段重复报告不重置计时，确认不得倒退到排队", () => {
  const stages = [];
  const context = new ToolContext(request("a"), stage => stages.push(stage));
  try {
    const queuedTimer = context.phaseTimer;
    context.setStage("queued"); assert.equal(context.phaseTimer, queuedTimer);
    context.setStage("awaiting_approval");
    const approvalTimer = context.phaseTimer;
    context.setStage("awaiting_approval"); assert.equal(context.phaseTimer, approvalTimer);
    assert.throws(() => context.setStage("queued"), /不允许倒退/);
    assert.deepEqual(stages, ["queued", "awaiting_approval"]);
  } finally { context.dispose(); }
});

test("运行阶段不得退回确认", async () => {
  const h = harness();
  await h.invoke(request("r", { toolName: "read_file" }), async context => {
    await context.approval(async () => true); return "invalid";
  });
  assert.equal(h.results()[0].errorCode, "PROTOCOL_ERROR");
});
