// 真实源码 Core + Shell 执行队列的协议冒烟；文件适配在临时目录模拟，不替代 IDE/GUI 验收。
const assert = require("node:assert/strict");
const http = require("node:http");
const fs = require("node:fs/promises");
const os = require("node:os");
const path = require("node:path");
const { execFile } = require("node:child_process");
const { promisify } = require("node:util");
const { RpcConnection } = require("../out/rpc");
const { ToolExecutions, ToolFailure } = require("../out/toolExecution");
const { ChangeStore } = require("../out/changes/store");
const { ChangeJournal } = require("../out/changes/journal");
const { changeSummary } = require("../out/changes/summary");
const { ChangeSync } = require("../out/changes/sync");
const { hash } = require("../out/changes/model");
const execute = promisify(execFile);
const coreHome = path.resolve(__dirname, "..", "..", "core");
const python = process.env.AGENT_PYTHON || (process.platform === "win32" ? "python" : "python3");

function toolsFor(scenario) {
  if (scenario === "cancel") { return [["write_file", { path: "cancelled.txt", content: "不应落盘" }]]; }
  if (scenario === "partial") {
    return ["partial.txt", "refused.txt", "skipped.txt"].map(name => ["write_file", { path: name, content: name }]);
  }
  if (scenario === "legacy") { return [["read_file", { path: "a.txt" }]]; }
  return [
    ["write_file", { path: "a.txt", content: "初始" }],
    ["edit_file", { path: "a.txt", old_string: "初始", new_string: "最终" }],
    ["write_file", { path: "b.txt", content: "B" }],
    ["write_file", { path: "c.txt", content: "C" }],
    ["run_command", { command: "npm test" }],
  ];
}

async function main() {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), "agent-lifecycle-"));
  const project = path.join(root, "project");
  await fs.mkdir(project);
  const modelRequests = [], received = [], sent = [], order = [], waiters = [], operations = [];
  let failure;
  const fail = error => { failure = error; for (const waiter of [...waiters]) { waiter.reject(error); } };
  function waitFor(predicate, timeout = 15000) {
    const found = received.find(predicate);
    if (found) { return Promise.resolve(found); }
    if (failure) { return Promise.reject(failure); }
    return new Promise((resolve, reject) => {
      const remove = () => { clearTimeout(timer); waiters.splice(waiters.indexOf(waiter), 1); };
      const waiter = { predicate, resolve: value => { remove(); resolve(value); }, reject: error => { remove(); reject(error); } };
      const timer = setTimeout(() => waiter.reject(new Error("等待协议事件超时")), timeout);
      waiters.push(waiter);
    });
  }
  function record(message) {
    received.push(message);
    for (const waiter of [...waiters]) { if (waiter.predicate(message)) { waiter.resolve(message); } }
  }
  const server = http.createServer((req, res) => {
    let body = "";
    req.on("data", chunk => { body += chunk; });
    req.on("end", () => {
      try {
        const parsed = JSON.parse(body), messages = parsed.messages || [];
        modelRequests.push(messages);
        const scenario = ["multi", "cancel", "partial", "legacy", "review"].find(name =>
          messages.some(message => message.role === "user" && String(message.content).includes(`CASE:${name}`)));
        const calls = toolsFor(scenario);
        const chunks = scenario === "review" || messages.some(message => message.role === "tool") ? [
          { choices: [{ delta: { content: "生命周期验证完成" } }] },
          { choices: [{ delta: {}, finish_reason: "stop" }] },
        ] : [
          { choices: [{ delta: { tool_calls: calls.map(([name, args], index) => ({
            index, id: "call_0", type: "function", function: { name, arguments: JSON.stringify(args) },
          })) } }] },
          { choices: [{ delta: {}, finish_reason: "tool_calls" }] },
        ];
        res.writeHead(200, { "Content-Type": "text/event-stream" });
        for (const chunk of chunks) { res.write(`data: ${JSON.stringify(chunk)}\n\n`); }
        res.end("data: [DONE]\n\n");
      } catch (error) { res.statusCode = 500; res.end(); fail(error); }
    });
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  const connection = new RpcConnection({ python, coreHome, projectId: "lifecycle-smoke", dataDir: path.join(root, "data") });
  const queue = new ToolExecutions();
  let legacy = false;
  connection.on("exit", (code, error) => { queue.disconnect(connection); fail(error || new Error(`Core 退出 ${code}`)); });
  connection.on("stderr", text => { if (text.includes("Traceback")) { process.stderr.write(text); } });
  async function run(context) {
    const request = context.request, args = request.params || {};
    if (args.path === "cancelled.txt") {
      await context.approval(signal => new Promise(resolve => {
        signal.addEventListener("abort", () => resolve(false), { once: true });
        record({ method: "test/approval", params: request });
      }));
      assert.fail("取消确认后不应继续执行");
    }
    if (args.path === "refused.txt") {
      throw new ToolFailure("PERMISSION_DENIED", "模拟用户拒绝", "not_executed");
    }
    if (request.permission !== "auto") { await context.approval(async () => true); }
    context.running();
    order.push(args.path || request.toolName);
    if (request.toolName === "run_command") {
      const script = "const f=require('fs');if(f.readFileSync('a.txt','utf8')!=='最终'||f.readFileSync('b.txt','utf8')!=='B'||f.readFileSync('c.txt','utf8')!=='C')process.exit(2);console.log('verified');";
      return (await execute(process.execPath, ["-e", script], { cwd: project })).stdout;
    }
    const target = path.join(project, args.path);
    if (request.toolName === "read_file") { return fs.readFile(target, "utf8"); }
    let text = args.content;
    if (request.toolName === "edit_file") {
      const before = await fs.readFile(target, "utf8");
      assert.ok(before.includes(args.old_string));
      text = before.replace(args.old_string, args.new_string);
    }
    context.check();
    await fs.writeFile(target, text, "utf8");
    context.committed = true;
    return `已写入 ${args.path}`;
  }
  function send(method, params) {
    sent.push({ method, params });
    if (legacy) {
      if (method === "tool/result") {
        operations.push(connection.request(method, { toolCallId: params.toolCallId, ok: params.ok,
          result: params.result, error: params.error }).catch(fail));
      }
    } else { connection.notify(method, params); }
  }
  connection.on("notification", message => {
    record(message);
    if (message.method === "tool/invoke") {
      const operation = queue.invoke(message.params, connection, send, run).catch(fail);
      operations.push(operation);
    } else if (message.method === "tool/cancel") {
      queue.cancel(connection, message.params.taskId, message.params.invocationId);
    }
  });
  const finish = taskId => waitFor(m => m.params?.taskId === taskId && ["chat/finish", "chat/error"].includes(m.method));
  const start = async scenario => (await connection.request("chat/start", {
    sessionId: scenario, message: `CASE:${scenario}`, contextSnapshot: { project_root: project },
  })).result.taskId;
  try {
    const hello = await waitFor(m => m.method === "core/hello");
    assert.ok(hello.params.capabilities.includes("tool-lifecycle-v2"));
    connection.notify("ide/hello", { protocolVersion: "1.0", ide: "lifecycle-smoke", capabilities: ["tool-lifecycle-v2"] });
    connection.notify("settings/update", { provider: "openai_compat", model: "mock", edit_review_mode: "before_apply",
      base_url: `http://127.0.0.1:${server.address().port}` });

    const multi = await start("multi");
    assert.equal((await finish(multi)).method, "chat/finish");
    assert.deepEqual(order, ["a.txt", "a.txt", "b.txt", "c.txt", "run_command"]);
    const invocations = received.filter(m => m.method === "tool/invoke" && m.params.taskId === multi).map(m => m.params);
    assert.equal(invocations.length, 5);
    assert.equal(new Set(invocations.map(p => p.invocationId)).size, 5);
    assert.equal(new Set(invocations.map(p => p.toolCallId)).size, 5);
    assert.ok(invocations.every(p => p.sessionId === "multi" && p.agentId && p.editReviewMode === "before_apply"));
    const command = invocations.at(-1);
    assert.equal(command.executionTimeoutSec, 120);
    const count = order.length;
    await queue.invoke(invocations[0], connection, send, async () => assert.fail("重复请求不应再写入"));
    assert.equal(order.length, count);
    const history = modelRequests.find(messages => messages.filter(m => m.role === "tool").length === 5);
    assert.ok(history, "下一轮模型应收到全部五项结果");
    const ends = received.filter(m => m.method === "chat/toolEnd" && m.params.taskId === multi);
    assert.equal(ends.length, 5); assert.ok(ends.every(m => m.params.state === "succeeded"));
    console.log("OK 三文件、同文件依赖编辑、命令屏障、重复模型 ID 与执行幂等");

    const cancelled = await start("cancel");
    await waitFor(m => m.method === "test/approval" && m.params.taskId === cancelled);
    await assert.rejects(connection.request("chat/start", { sessionId: "cancel", message: "重复启动" }), /仍有任务/);
    connection.notify("chat/cancel", { taskId: cancelled });
    const cancelledEnd = await finish(cancelled);
    assert.equal(cancelledEnd.method, "chat/error"); assert.equal(cancelledEnd.params.error.code, "CANCELLED");
    await Promise.all(operations);
    await assert.rejects(fs.stat(path.join(project, "cancelled.txt")), { code: "ENOENT" });
    assert.ok(sent.some(m => m.method === "tool/result" && m.params.taskId === cancelled && m.params.state === "not_executed"));
    console.log("OK 会话忙态、确认撤回、取消后不落盘及终态反馈");

    const partial = await start("partial");
    assert.equal((await finish(partial)).method, "chat/finish");
    assert.equal(await fs.readFile(path.join(project, "partial.txt"), "utf8"), "partial.txt");
    for (const name of ["refused.txt", "skipped.txt"]) {
      await assert.rejects(fs.stat(path.join(project, name)), { code: "ENOENT" });
    }
    assert.ok(received.some(m => m.method === "chat/toolEnd" && m.params.taskId === partial && m.params.errorCode === "SKIPPED_AFTER_FAILURE"));
    console.log("OK 部分成功保留，拒绝后剩余副作用明确跳过");

    legacy = true;
    connection.notify("ide/hello", { protocolVersion: "1.0", ide: "legacy-smoke", capabilities: [] });
    // R02: an unmanaged Shell counts as restricted, so the legacy wire-format
    // scenario still needs trust before reading project files.
    // R02 之后未声明信任的 Shell 按受限处理，旧格式场景也要先交信任才能读文件。
    const trusted = await connection.request("workspace/trust", { state: "trusted", epoch: 1, source: "smoke" });
    assert.equal(trusted.result.accepted, true);
    const old = await start("legacy");
    assert.equal((await finish(old)).method, "chat/finish");
    const oldInvoke = received.find(m => m.method === "tool/invoke" && m.params.taskId === old).params;
    assert.equal(oldInvoke.toolCallId, oldInvoke.invocationId); assert.notEqual(oldInvoke.toolCallId, "call_0");
    console.log("OK 旧 Shell 唯一传输 ID 与旧格式结果回填");

    const store = new ChangeStore(path.join(root, "ledger"), "smoke-root"), journal = new ChangeJournal(store);
    const version = text => ({ bytes: Buffer.from(text) });
    const request = { invocationId: "review-edit", fingerprint: hash(Buffer.from("edit")), sessionId: "review", agentId: "agent",
      taskId: "review-task", toolCallId: "call_0", toolName: "write_file", path: "review.txt", pathKey: "review.txt" };
    await journal.prepare(request, version("用户原有内容"), version("AI 内容"));
    await fs.writeFile(path.join(project, "review.txt"), "AI 内容");
    await journal.settle(request.invocationId, version("AI 内容"));
    connection.notify("ide/hello", { protocolVersion: "1.0", ide: "review-smoke", capabilities: ["tool-lifecycle-v2", "change-review-v1"] });
    const sync = new ChangeSync(async id => changeSummary(await store.load(), id),
      page => connection.request("changes/snapshot", page, 10000), () => connection.isAlive());
    await assert.rejects(connection.request("chat/start", { sessionId: "review", message: "CASE:review", reviewRevision: 2 }), /核对/);
    await sync.sync("review");
    await assert.rejects(connection.request("session/delete", { sessionId: "review" }), /变更/);
    let manifest = await store.load(); const change = manifest.changes[0];
    await journal.prepare({ ...request, invocationId: "review-undo", fingerprint: hash(Buffer.from("undo")), agentId: "user", action: "undo",
      changeId: change.id, expectedRevision: change.revision }, version("AI 内容"), version("用户原有内容"));
    await fs.writeFile(path.join(project, "review.txt"), "用户原有内容"); await journal.settle("review-undo", version("用户原有内容"));
    const reviewed = await sync.sync("review");
    await assert.rejects(connection.request("chat/start", { sessionId: "review", message: "CASE:review", reviewRevision: 2 }), /更新/);
    const reviewTask = (await connection.request("chat/start", { sessionId: "review", message: "CASE:review", reviewRevision: reviewed.revision,
      contextSnapshot: { project_root: project } })).result.taskId;
    assert.equal((await finish(reviewTask)).method, "chat/finish");
    assert.ok(modelRequests.some(messages => messages[0].content.includes('"status": "undone"') && messages[0].content.includes("review.txt")));
    const detail = (await connection.request("session/get", { sessionId: "review" })).result;
    assert.equal(detail.reviewSummary.changes[0].status, "undone");
    assert.ok(!detail.messages.some(message => String(message.content).includes("本地变更审阅")));
    // 重新握手模拟新连接的同步门禁，持久化摘要不能替代本连接账本核对。
    connection.notify("ide/hello", { protocolVersion: "1.0", ide: "review-reconnect", capabilities: ["change-review-v1"] });
    await assert.rejects(connection.request("session/delete", { sessionId: "review" }), /核对/);
    await sync.sync("review"); await connection.request("session/delete", { sessionId: "review" });
    assert.equal(await fs.readFile(path.join(project, "review.txt"), "utf8"), "用户原有内容");
    console.log("OK 真实账本摘要、Undo 模型反馈、版本门禁、重连核对与历史删除保护");
    if (failure) { throw failure; }
  } finally {
    queue.disconnect(connection);
    connection.dispose();
    await Promise.all(operations);
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
    // 仅清理本次生成的临时测试目录。
    await fs.rm(root, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
  }
}

const watchdog = setTimeout(() => { console.error("FAIL 生命周期冒烟超时"); process.exit(1); }, 60000);
main().then(() => { clearTimeout(watchdog); console.log("LIFECYCLE SMOKE PASS"); })
  .catch(error => { clearTimeout(watchdog); console.error(error); process.exitCode = 1; });
