const test = require("node:test");
const assert = require("node:assert/strict");
const { EventEmitter } = require("node:events");
const { PassThrough, Writable } = require("node:stream");
const cp = require("node:child_process");
const path = require("node:path");
const os = require("node:os");
const { RpcConnection } = require("../out/rpc");

function harness(write) {
  const frames = [], exits = [];
  const child = new EventEmitter();
  child.stdout = new PassThrough();
  child.stderr = new PassThrough();
  child.stdin = new Writable({ write: write || ((chunk, encoding, done) => {
    frames.push(JSON.parse(chunk.toString())); done();
  }) });
  child.exitCode = null;
  child.killed = false;
  child.kill = () => { child.killed = true; return true; };
  const original = cp.spawn;
  cp.spawn = () => child;
  let connection;
  try { connection = new RpcConnection({ executable: process.execPath, projectId: "test", dataDir: "unused" }); }
  finally { cp.spawn = original; }
  connection.on("exit", (...args) => exits.push(args));
  const reply = value => child.stdout.write(`${JSON.stringify(value)}\n`);
  return { child, connection, frames, exits, reply };
}

test("RPC 正常配对、分片及迟到重复响应", async () => {
  const h = harness();
  const first = h.connection.request("first", {}), second = h.connection.request("second", {});
  h.reply({ id: h.frames[1].id, ok: true, result: { value: 2 } });
  const response = JSON.stringify({ id: h.frames[0].id, ok: true, result: { value: 1 } });
  h.child.stdout.write(response.slice(0, 10)); h.child.stdout.write(response.slice(10) + "\n");
  assert.equal((await first).result.value, 1); assert.equal((await second).result.value, 2);
  h.reply({ id: h.frames[0].id, ok: false });
  h.connection.dispose();
});

test("释放连接立即拒绝所有等待请求及之后的请求", async () => {
  const h = harness();
  const pending = assert.rejects(h.connection.request("pending", {}), /已释放/);
  h.connection.dispose(); h.connection.dispose();
  await pending;
  await assert.rejects(h.connection.request("late", {}), /已释放/);
  h.connection.notify("late", {});
  assert.equal(h.frames.length, 1); assert.equal(h.exits.length, 0);
  assert.equal(h.connection.isAlive(), false); assert.equal(h.child.killed, true);
});

test("写回调失败与管道 error 只触发一次断连", async () => {
  const h = harness((chunk, encoding, done) => done(new Error("模拟 EPIPE")));
  await assert.rejects(h.connection.request("write", {}), /EPIPE/);
  h.child.emit("exit", 1); h.child.emit("error", new Error("重复错误"));
  assert.equal(h.exits.length, 1); assert.equal(h.connection.isAlive(), false);
  await assert.rejects(h.connection.request("late", {}), /EPIPE/);
});

test("同步写失败、销毁与结束的输入流不会留下等待请求", async () => {
  for (const mode of ["throw", "destroy", "end"]) {
    const h = harness();
    if (mode === "throw") { h.child.stdin.write = () => { throw new Error("同步失败"); }; }
    else if (mode === "destroy") { h.child.stdin.destroy(); }
    else { h.child.stdin.end(); }
    await assert.rejects(h.connection.request("write", {}));
    assert.equal(h.exits.length, 1); assert.equal(h.child.killed, true);
  }
});

test("序列化失败不登记请求，也不关闭健康连接", async () => {
  const h = harness(), params = {};
  params.self = params;
  await assert.rejects(h.connection.request("invalid", params), /circular/i);
  assert.equal(h.connection.isAlive(), true); assert.equal(h.frames.length, 0);
  h.connection.dispose();
});

test("进程退出会撤回等待请求，迟到通知不重新激活连接", async () => {
  const h = harness(), notifications = [];
  h.connection.on("notification", message => notifications.push(message));
  const pending = assert.rejects(h.connection.request("pending", {}), /已退出/);
  h.child.emit("exit", 7);
  h.reply({ method: "tool/invoke", params: {} });
  await pending;
  assert.equal(h.exits.length, 1); assert.equal(h.exits[0][0], 7);
  assert.equal(notifications.length, 0);
});

test("stdout 断开但进程未退出时也完成收尾", async () => {
  const h = harness();
  const pending = assert.rejects(h.connection.request("pending", {}), /输出流/);
  h.child.stdout.end();
  await pending;
  assert.equal(h.exits.length, 1); assert.equal(h.child.killed, true);
});

test("Core 握手缓存、超时和释放都能结束等待，监听器不泄漏", async () => {
  const h = harness();
  await assert.rejects(h.connection.coreHello(5), /握手超时/);
  assert.equal(h.connection.listenerCount("notification"), 0); assert.equal(h.connection.listenerCount("closed"), 0);
  const hello = h.connection.coreHello();
  h.reply({ method: "core/hello", params: { capabilities: ["change-review-v1"] } });
  assert.deepEqual(await hello, { capabilities: ["change-review-v1"] });
  assert.deepEqual(await h.connection.coreHello(), await hello); h.connection.dispose();
  await assert.rejects(h.connection.coreHello(), /已释放/);
  const other = harness(), pending = assert.rejects(other.connection.coreHello(), /已释放/);
  other.connection.dispose(); await pending; assert.equal(other.connection.listenerCount("closed"), 0);
});

test("摘要请求超时清除等待表，迟到响应不会干扰新请求", async () => {
  const h = harness();
  await assert.rejects(h.connection.request("changes/snapshot", {}, 5), /确认超时/);
  assert.equal(h.connection.pending.size, 0);
  const next = h.connection.request("next", {}, 1000);
  h.reply({ id: h.frames[0].id, ok: true, result: {} });
  assert.equal(h.connection.pending.size, 1);
  h.reply({ id: h.frames[1].id, ok: true, result: { received: true } });
  assert.equal((await next).result.received, true); assert.equal(h.connection.pending.size, 0);
  h.connection.dispose();
});

test("不存在的真实可执行文件不会触发未处理 error 或永久挂起", { timeout: 5000 }, async () => {
  const connection = new RpcConnection({
    executable: path.join(os.tmpdir(), `agent-not-found-${process.pid}-${Date.now()}`),
    projectId: "test", dataDir: os.tmpdir(),
  });
  let exits = 0;
  connection.on("exit", () => exits++);
  await assert.rejects(connection.request("hello", {}));
  assert.equal(exits, 1); assert.equal(connection.isAlive(), false);
  connection.dispose();
});
