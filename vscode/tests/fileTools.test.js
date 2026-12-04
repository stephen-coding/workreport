const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs/promises");
const { join, resolve } = require("node:path");
const { tmpdir } = require("node:os");
const Module = require("node:module");
const { decodeText } = require("../out/changes/text");
const fixture = require("../../tests/fixtures/change-ledger-v1.json");

// 模拟宿主 API，读写仍发生在真实临时项目；不启动用户 IDE。
let writes = 0, approvals = 0, beforeWrite, afterWrite, beforeApprove;
const documents = [];
const uri = path => ({ scheme: "file", fsPath: resolve(path), toString: () => `file://${resolve(path)}` });
const vscode = {
  Uri: { file: uri, from: value => ({ ...value, toString: () => `${value.scheme}:${value.path}` }) },
  workspace: {
    textDocuments: documents, registerTextDocumentContentProvider: () => ({}), onDidCloseTextDocument: () => ({}),
    fs: {
      createDirectory: value => fs.mkdir(value.fsPath, { recursive: true }),
      writeFile: async (value, bytes) => {
        if (beforeWrite) { await beforeWrite(value, bytes); }
        writes++; await fs.writeFile(value.fsPath, bytes);
        for (const document of documents.filter(doc => doc.uri.fsPath === value.fsPath)) {
          document.text = decodeText(Buffer.from(bytes)).text; document.version++;
        }
        if (afterWrite) { await afterWrite(value, bytes); }
      },
      delete: async value => { writes++; await fs.unlink(value.fsPath); },
    },
  },
  commands: { executeCommand: async () => {} },
  window: { createQuickPick: () => {
    let accept;
    return { selectedItems: [{ label: "允许" }], onDidAccept: callback => { accept = callback; }, onDidHide: () => {}, dispose: () => {},
      show: () => { approvals++; Promise.resolve(beforeApprove?.()).then(() => accept()); } };
  } },
};
const load = Module._load;
Module._load = function(name, ...args) { return name === "vscode" ? vscode : load.call(this, name, ...args); };
const { ToolRunner } = require("../out/tools");
Module._load = load;

async function harness(t) {
  writes = 0; approvals = 0; beforeWrite = afterWrite = beforeApprove = undefined; documents.length = 0;
  const dir = await fs.mkdtemp(join(tmpdir(), "file-tools-")), root = join(dir, "project"), data = join(dir, "data");
  await fs.mkdir(root);
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  let runner = new ToolRunner(root, data);
  const connection = { request: async (method, result) => { frames.push({ method, ...result }); }, notify: () => {} };
  const frames = [];
  const invoke = async (id, toolName, params, extra = {}) => {
    await runner.onToolInvoke({ invocationId: id, toolCallId: "call_0", sessionId: "s", taskId: "t", agentId: "a", permission: "auto", toolName, params, ...extra }, connection);
    return frames.at(-1);
  };
  return { root, invoke, frames, service: () => runner.changeService(),
    summary: id => runner.reviewSummary(id), sync: listener => runner.setReviewSync(listener),
    review: (request, busy = false, confirm) => runner.reviewChanges(request, () => busy, confirm),
    restart: () => { runner = new ToolRunner(root, data); },
    put: (path, text) => fs.writeFile(join(root, path), text),
    read: path => fs.readFile(join(root, path)),
  };
}
const success = result => { assert.equal(result.ok, true, JSON.stringify(result)); return result; };

for (const item of fixture.snapshots.filter(item => item.hex !== null)) {
  test(`生产文件工具接线：${item.name} 编码与原始字节回退`, async t => {
    const h = await harness(t), original = Buffer.from(item.hex, "hex");
    await h.put("a", original);
    success(await h.invoke("read", "read_file", { path: "a" }));
    success(await h.invoke("write", "write_file", { path: "a", content: "新文本\r\n" }));
    assert.equal(decodeText(await h.read("a")).charset, item.charset);
    assert.equal(decodeText(await h.read("a")).bom, item.bom);
    h.restart();
    success(await h.invoke("undo", "revert_file", { path: "a" }));
    assert.deepEqual(await h.read("a"), original);
  });
}

test("一次三文件新增修改删除，删除始终确认，重启重复调用不再次写入", async t => {
  const h = await harness(t); await h.put("b", "用户原有改动"); await h.put("c", "remove");
  success(await h.invoke("rb", "read_file", { path: "b" })); success(await h.invoke("rc", "read_file", { path: "c" }));
  const first = success(await h.invoke("a", "write_file", { path: "a", content: "" }));
  success(await h.invoke("b", "edit_file", { path: "b", old_string: "用户", new_string: "保留用户" }));
  success(await h.invoke("c", "delete_file", { path: "c" }));
  assert.equal(approvals, 1); assert.equal(writes, 3);
  const service = await h.service(), m = await service.journal.store.load();
  assert.deepEqual(m.changes.map(c => c.kind), ["created", "modified", "deleted"]);
  assert.equal(first.changeRefs.length, 1);
  h.restart();
  const replay = success(await h.invoke("a", "write_file", { path: "a", content: "" }));
  assert.equal(replay.result, first.result); assert.deepEqual(replay.changeRefs, first.changeRefs); assert.equal(writes, 3);
  assert.equal((await h.invoke("a", "write_file", { path: "a", content: "different" })).errorCode, "PROTOCOL_ERROR");
  success(await h.invoke("revert-a", "revert_file", { path: "a" }));
  success(await h.invoke("revert-b", "revert_file", { path: "b" }));
  success(await h.invoke("revert-c", "revert_file", { path: "c" }));
  await assert.rejects(h.read("a"), { code: "ENOENT" });
  assert.equal((await h.read("b")).toString(), "用户原有改动"); assert.equal((await h.read("c")).toString(), "remove");
});

test("文件工具完成后同步归属会话摘要，同步失败不抹掉真实落盘结果", async t => {
  const h = await harness(t), observed = [];
  h.sync(async id => { observed.push(await h.summary(id)); throw new Error("模拟 Core 摘要确认失败"); });
  success(await h.invoke("write", "write_file", { path: "a", content: "AI" }));
  assert.equal(observed.length, 1); assert.equal(observed[0].changes[0].status, "pending");
  assert.equal(h.frames[0].state, "succeeded"); assert.equal((await h.read("a")).toString(), "AI");
  success(await h.invoke("read", "read_file", { path: "a" })); assert.equal(observed.length, 1);
  assert.deepEqual((await h.summary("other")).changes, []);
});

test("含二进制控制字符的新增和修改在写入及记账前拒绝", async t => {
  const h = await harness(t);
  assert.equal((await h.invoke("new", "write_file", { path: "new", content: "x\0" })).errorCode, "BINARY_FILE");
  await h.put("a", "original"); success(await h.invoke("read", "read_file", { path: "a" }));
  assert.equal((await h.invoke("edit", "edit_file", { path: "a", old_string: "original", new_string: "\u0007" })).errorCode, "BINARY_FILE");
  assert.equal(writes, 0); assert.equal((await h.read("a")).toString(), "original");
  assert.equal((await (await h.service()).journal.store.load()).operations.length, 0);
});

test("未读取、另一成员、外部保存及 dirty 文档均拒绝覆盖", async t => {
  const h = await harness(t); await h.put("a", "original");
  assert.equal((await h.invoke("no-read", "write_file", { path: "a", content: "x" })).errorCode, "READ_REQUIRED");
  success(await h.invoke("read", "read_file", { path: "a" }));
  assert.equal((await h.invoke("other", "write_file", { path: "a", content: "x" }, { agentId: "other" })).errorCode, "READ_REQUIRED");
  await h.put("a", "manual");
  assert.equal((await h.invoke("changed", "delete_file", { path: "a" })).errorCode, "FILE_CHANGED");
  const document = { uri: uri(join(h.root, "a")), isDirty: true, version: 1, getText: () => "unsaved" };
  documents.push(document);
  assert.equal((await h.invoke("dirty", "read_file", { path: "a" })).errorCode, "DIRTY_DOCUMENT");
  assert.equal(writes, 0); assert.equal((await h.read("a")).toString(), "manual");
});

test("确认期间文档版本变化阻止写入，即使字节内容未变", async t => {
  const h = await harness(t); await h.put("a", "original");
  const document = { uri: uri(join(h.root, "a")), isDirty: false, version: 1, text: "original", getText() { return this.text; } };
  documents.push(document);
  success(await h.invoke("read", "read_file", { path: "a" }));
  beforeApprove = () => { document.version++; };
  const result = await h.invoke("edit", "write_file", { path: "a", content: "next" }, { permission: "preview" });
  assert.equal(result.errorCode, "FILE_CHANGED"); assert.equal(writes, 0);
});

test("真实写失败不破坏前一次基线，revert 仍恢复成功编辑", async t => {
  const h = await harness(t); await h.put("a", "original");
  success(await h.invoke("read", "read_file", { path: "a" }));
  success(await h.invoke("first", "write_file", { path: "a", content: "first" }));
  beforeWrite = () => { throw new Error("模拟磁盘 IO 失败"); };
  const failed = await h.invoke("failed", "write_file", { path: "a", content: "second" });
  assert.equal(failed.ok, false);
  const m = await (await h.service()).journal.store.load();
  assert.deepEqual(failed.changeRefs, [m.changes[0].id]);
  h.restart();
  const replay = await h.invoke("failed", "write_file", { path: "a", content: "second" });
  assert.equal(replay.errorCode, "OPERATION_ABORTED"); assert.deepEqual(replay.changeRefs, failed.changeRefs);
  assert.equal(m.operations.at(-1).status, "aborted"); assert.equal(m.changes.length, 1);
  beforeWrite = undefined;
  success(await h.invoke("undo", "revert_file", { path: "a" }));
  assert.equal((await h.read("a")).toString(), "original");
});

test("提交时手工编辑保留磁盘证据，标记冲突且不保存 dirty buffer", async t => {
  const h = await harness(t); await h.put("a", "original");
  const document = { uri: uri(join(h.root, "a")), isDirty: false, version: 1, text: "original", getText() { return this.text; } };
  documents.push(document); success(await h.invoke("read", "read_file", { path: "a" }));
  afterWrite = () => { document.isDirty = true; document.text = "user buffer"; document.version++; };
  const result = await h.invoke("write", "write_file", { path: "a", content: "AI" });
  assert.equal(result.ok, false); assert.equal(result.state, "unknown");
  const m = await (await h.service()).journal.store.load();
  assert.equal(m.changes[0].status, "conflict"); assert.equal(m.operations[0].status, "recovery_conflict");
  assert.deepEqual(result.changeRefs, [m.changes[0].id]);
  assert.equal((await h.read("a")).toString(), "AI"); assert.equal(document.text, "user buffer");
});

test("写成功后账本提交失败返回 unknown，重启仅核对不重放", async t => {
  const h = await harness(t), service = await h.service();
  const save = service.journal.store.save.bind(service.journal.store);
  service.journal.store.save = async (m, blobs) => {
    if (m.operations.some(op => op.status === "applied")) { throw new Error("模拟索引刷盘失败"); }
    return save(m, blobs);
  };
  const failed = await h.invoke("write", "write_file", { path: "a", content: "AI" });
  assert.equal(failed.errorCode, "TOOL_RESULT_UNKNOWN"); assert.equal(failed.state, "unknown");
  assert.equal((await service.journal.store.load()).operations[0].status, "prepared");
  assert.deepEqual(failed.changeRefs, [(await service.journal.store.load()).changes[0].id]);
  h.restart(); success(await h.invoke("write", "write_file", { path: "a", content: "AI" }));
  assert.equal(writes, 1); assert.equal((await h.read("a")).toString(), "AI");
});

test("prepared 后取消不落盘，提交后取消不假报未执行", async t => {
  const h = await harness(t), service = await h.service();
  const file = await service.capture("a"), request = { invocationId: "cancel", fingerprint: "a".repeat(64), sessionId: "s", agentId: "a",
    taskId: "t", toolCallId: "call", toolName: "write_file", path: "a", pathKey: "a" };
  await service.ready();
  const prepare = service.journal.prepare.bind(service.journal);
  let cancelled = false, preparedChange;
  service.journal.prepare = async (...args) => { const result = await prepare(...args); cancelled = true; return result; };
  await assert.rejects(service.apply(request, file, { bytes: Buffer.from("x") }, {
    check: () => { if (cancelled) { throw new Error("cancelled"); } }, committed: () => assert.fail(),
    prepared: op => { preparedChange = op.changeId; },
  }), /cancelled/);
  assert.equal(writes, 0); assert.equal((await service.journal.store.load()).operations[0].status, "aborted");
  assert.equal(preparedChange, (await service.journal.store.load()).changes[0].id);
  service.journal.prepare = prepare;
  let committed = false;
  const op = await service.apply({ ...request, invocationId: "late" }, await service.capture("a"), { bytes: Buffer.from("x") }, {
    check: () => { if (committed) { throw new Error("late cancel"); } }, committed: () => { committed = true; },
  });
  assert.equal(op.status, "applied");
});

async function reviewRequest(h, actionId, action = "undo", changeId) {
  const m = await (await h.service()).journal.store.load();
  const set = m.changeSets.find(s => s.sessionId === "s" && s.closedAt === null);
  return { actionId, action, sessionId: "s", changeSetId: set.id, revision: set.revision, ...(changeId ? { changeId } : {}) };
}

test("全部 Undo 跳过手工冲突和 dirty 文档，继续安全项且不影响其他会话", async t => {
  const h = await harness(t);
  for (const path of ["a", "b", "c", "dirty"]) {
    await h.put(path, `before-${path}`); success(await h.invoke(`r-${path}`, "read_file", { path }));
    success(await h.invoke(`w-${path}`, "write_file", { path, content: `AI-${path}` }));
  }
  success(await h.invoke("other", "write_file", { path: "other", content: "other-session" }, { sessionId: "other" }));
  await h.put("b", "manual");
  documents.push({ uri: uri(join(h.root, "dirty")), isDirty: true, version: 1, getText: () => "unsaved" });
  const request = await reviewRequest(h, "all");
  const result = await h.review(request);
  assert.deepEqual([result.succeeded, result.conflicts, result.failed], [2, 2, 0]);
  assert.equal((await h.read("a")).toString(), "before-a"); assert.equal((await h.read("c")).toString(), "before-c");
  assert.equal((await h.read("b")).toString(), "manual"); assert.equal((await h.read("other")).toString(), "other-session");
  const count = writes; h.restart();
  assert.deepEqual(await h.review(request), result); assert.equal(writes, count);
  await assert.rejects(h.review({ ...request, action: "keep" }), { code: "PROTOCOL_ERROR" });
});

test("单项 Keep 不写文件，重复点击共享持久化结果，新编辑使用新基线", async t => {
  const h = await harness(t); success(await h.invoke("first", "write_file", { path: "a", content: "first" }));
  const m = await (await h.service()).journal.store.load(), request = await reviewRequest(h, "keep", "keep", m.changes[0].id);
  const results = await Promise.all([h.review(request), h.review(request)]);
  assert.deepEqual(results[0], results[1]); assert.equal(results[0].succeeded, 1); assert.equal(writes, 1);
  success(await h.invoke("second", "write_file", { path: "a", content: "second" }));
  const next = await (await h.service()).journal.store.load();
  assert.equal(next.changes.length, 2); assert.notEqual(next.changes[1].id, m.changes[0].id);
  const undo = await h.review(await reviewRequest(h, "undo")); assert.equal(undo.succeeded, 1);
  assert.equal((await h.read("a")).toString(), "first");
});

test("过期集合、伪造 changeId、其他会话及忙态拒绝用户操作", async t => {
  const h = await harness(t); success(await h.invoke("first", "write_file", { path: "a", content: "AI" }));
  const request = await reviewRequest(h, "invalid");
  for (const extra of [{ revision: request.revision - 1 }, { changeId: "forged" }, { sessionId: "other" }]) {
    await assert.rejects(h.review({ ...request, ...extra }), { code: "STALE_REVISION" });
  }
  await assert.rejects(h.review(request, true), { code: "SESSION_BUSY" });
  assert.equal(writes, 1); assert.equal((await (await h.service()).journal.store.load()).reviewActions?.length ?? 0, 0);
});

test("批量 Undo 中断后只核对已提交项，不续写尚未开始的文件", async t => {
  const h = await harness(t);
  success(await h.invoke("a", "write_file", { path: "a", content: "AI-a" }));
  success(await h.invoke("b", "write_file", { path: "b", content: "AI-b" }));
  const request = await reviewRequest(h, "interrupted"), service = await h.service();
  const save = service.journal.store.save.bind(service.journal.store);
  service.journal.store.save = async (m, blobs) => {
    if (m.reviewActions?.some(a => a.items.some(i => i.state !== "waiting"))) { throw new Error("模拟结果持久化中断"); }
    return save(m, blobs);
  };
  await assert.rejects(h.review(request), /模拟结果持久化中断/);
  await assert.rejects(h.read("a"), { code: "ENOENT" }); assert.equal((await h.read("b")).toString(), "AI-b");
  h.restart(); const result = await h.review(request);
  assert.deepEqual([result.succeeded, result.conflicts, result.failed], [1, 0, 1]);
  assert.equal(result.items[1].errorCode, "ACTION_INTERRUPTED"); assert.equal(writes, 3);
  assert.deepEqual(await h.review(request), result);
});

test("摘要读取核对中断的审阅动作，不续写未开始文件，保存失败后可重试", async t => {
  const h = await harness(t);
  success(await h.invoke("a", "write_file", { path: "a", content: "AI-a" }));
  success(await h.invoke("b", "write_file", { path: "b", content: "AI-b" }));
  const request = await reviewRequest(h, "orphaned"), service = await h.service();
  const save = service.journal.store.save.bind(service.journal.store);
  service.journal.store.save = async (m, blobs) => {
    if (m.reviewActions?.some(a => a.items.some(i => i.state !== "waiting"))) { throw new Error("模拟结果持久化中断"); }
    return save(m, blobs);
  };
  await assert.rejects(h.review(request), /模拟结果持久化中断/);
  await assert.rejects(h.read("a"), { code: "ENOENT" });
  assert.equal((await service.journal.store.load()).reviewActions[0].completedAt, null);
  const count = writes; h.restart();
  const store = (await h.service()).journal.store, blocking = store.save.bind(store);
  store.save = async (m, blobs) => {
    if (m.reviewActions?.some(a => a.completedAt !== null)) { throw new Error("模拟恢复结果保存失败"); }
    return blocking(m, blobs);
  };
  await assert.rejects(h.summary("s"), /模拟恢复结果保存失败/);
  // 保存失败时磁盘上的动作仍未完成，不能当作已核对。
  assert.equal((await store.load()).reviewActions[0].completedAt, null); assert.equal(writes, count);
  store.save = blocking;
  const summary = await h.summary("s"), recovered = await store.load();
  assert.notEqual(recovered.reviewActions[0].completedAt, null); assert.equal(summary.revision, recovered.revision);
  assert.deepEqual(recovered.reviewActions[0].items.map(i => i.state), ["succeeded", "failed"]);
  assert.equal(recovered.reviewActions[0].items[1].errorCode, "ACTION_INTERRUPTED");
  await assert.rejects(h.read("a"), { code: "ENOENT" }); assert.equal((await h.read("b")).toString(), "AI-b");
  assert.equal(writes, count); assert.equal((await h.summary("s")).revision, recovered.revision);
  const again = await h.review(request);
  assert.deepEqual([again.succeeded, again.conflicts, again.failed], [1, 0, 1]); assert.equal(writes, count);
});

test("Keep 在 prepared 后被取消不会错误标记为已接受", async t => {
  const h = await harness(t); success(await h.invoke("a", "write_file", { path: "a", content: "AI" }));
  const service = await h.service(), base = { invocationId: "cancel-keep", fingerprint: "c".repeat(64), sessionId: "s", agentId: "user",
    taskId: "review", toolCallId: "", toolName: "user_keep", path: "a", pathKey: "a" };
  const restore = await service.restoreRequest(base, "keep");
  let cancel = false;
  await assert.rejects(service.apply(restore.request, await service.capture("a"), restore.after, {
    check: () => { if (cancel) { throw new Error("cancelled"); } }, committed: () => assert.fail(), prepared: () => { cancel = true; },
  }), /cancelled/);
  const m = await service.journal.store.load();
  assert.equal(m.changes[0].status, "pending"); assert.equal(m.operations.at(-1).status, "aborted"); assert.equal(writes, 1);
});

test("明确结束跟踪保留当前内容及全部冲突证据，重启不重复确认", async t => {
  const h = await harness(t); await h.put("a", "before"); success(await h.invoke("read", "read_file", { path: "a" }));
  afterWrite = async () => h.put("a", "external");
  assert.equal((await h.invoke("write", "write_file", { path: "a", content: "AI" })).ok, false);
  afterWrite = undefined;
  const service = await h.service(), original = await service.journal.store.load(), change = original.changes[0];
  const request = await reviewRequest(h, "accept", "keep_current", change.id);
  let confirmations = 0;
  const result = await h.review(request, false, async path => { assert.equal(path, "a"); confirmations++; return true; });
  assert.equal(result.succeeded, 1); assert.equal(writes, 1); assert.equal((await h.read("a")).toString(), "external");
  const accepted = await service.journal.store.load();
  assert.equal(accepted.changes[0].status, "kept"); assert.notEqual(accepted.changeSets[0].closedAt, null);
  assert.deepEqual(accepted.changes[0].before, change.before); assert.deepEqual(accepted.changes[0].after, change.after);
  assert.deepEqual(accepted.operations[0].observed, original.operations[0].observed);
  assert.equal(accepted.operations[0].status, "recovery_conflict");
  assert.equal(accepted.operations[0].resolvedBy, accepted.operations.at(-1).invocationId);
  h.restart(); assert.deepEqual(await h.review(request, false, async () => { confirmations++; return true; }), result);
  assert.equal(confirmations, 1); assert.equal(writes, 1);
  success(await h.invoke("r-next", "read_file", { path: "a" }));
  success(await h.invoke("next", "write_file", { path: "a", content: "next" }));
  const next = await (await h.service()).journal.store.load(); assert.notEqual(next.changes[1].id, change.id);
  assert.equal((await service.journal.store.bytes(next.changes[1].before)).toString(), "external");
});

test("结束跟踪必须逐项明确确认，dirty 或确认期间变化仍拒绝", async t => {
  const h = await harness(t); success(await h.invoke("write", "write_file", { path: "a", content: "AI" }));
  const service = await h.service(), change = (await service.journal.store.load()).changes[0];
  const request = await reviewRequest(h, "deny", "keep_current", change.id);
  const denied = await h.review(request); assert.equal(denied.items[0].errorCode, "PERMISSION_DENIED");
  const all = { ...request, actionId: "all" }; delete all.changeId;
  await assert.rejects(h.review(all, false, async () => assert.fail()), { code: "INVALID_ARGUMENT" });
  const document = { uri: uri(join(h.root, "a")), version: 1, isDirty: true, getText: () => "unsaved" };
  documents.push(document);
  assert.equal((await h.review({ ...request, actionId: "dirty" }, false, async () => assert.fail())).items[0].errorCode, "DIRTY_DOCUMENT");
  documents.length = 0;
  const raced = await h.review({ ...request, actionId: "race" }, false, async () => { await h.put("a", "manual"); return true; });
  assert.equal(raced.conflicts, 1); assert.equal(raced.items[0].errorCode, "FILE_CHANGED");
  assert.equal((await service.journal.store.load()).changes[0].status, "pending"); assert.equal(writes, 1);
  assert.equal((await h.read("a")).toString(), "manual");
});

test("结束跟踪持久化失败不丢冲突，之后可用新动作安全重试", async t => {
  const h = await harness(t); success(await h.invoke("write", "write_file", { path: "a", content: "AI" }));
  await h.put("a", "manual");
  const service = await h.service(), change = (await service.journal.store.load()).changes[0];
  const request = await reviewRequest(h, "fail", "keep_current", change.id), save = service.journal.store.save.bind(service.journal.store);
  service.journal.store.save = async (m, blobs) => {
    if (m.operations.some(op => op.action === "keep_current")) { throw new Error("模拟持久化失败"); }
    return save(m, blobs);
  };
  assert.equal((await h.review(request, false, async () => true)).failed, 1);
  assert.equal((await service.journal.store.load()).changes[0].status, "pending");
  service.journal.store.save = save;
  assert.equal((await h.review({ ...request, actionId: "retry" }, false, async () => true)).succeeded, 1);
  assert.equal(writes, 1); assert.equal((await h.read("a")).toString(), "manual");
});

test("用户审阅参数在初始化等待前冻结", async t => {
  const h = await harness(t); success(await h.invoke("write", "write_file", { path: "a", content: "AI" }));
  const request = await reviewRequest(h, "frozen", "keep");
  const pending = h.review(request); request.action = "undo"; request.actionId = "changed";
  const result = await pending; assert.equal(result.actionId, "frozen"); assert.equal(result.succeeded, 1);
  assert.equal(writes, 1); assert.equal((await h.read("a")).toString(), "AI");
});

test("持久化 prepared 失败禁止项目写入", async t => {
  const h = await harness(t), service = await h.service();
  service.journal.store.save = async () => { throw new Error("磁盘已满"); };
  assert.equal((await h.invoke("write", "write_file", { path: "a", content: "x" })).ok, false);
  assert.equal(writes, 0); await assert.rejects(h.read("a"), { code: "ENOENT" });
});
