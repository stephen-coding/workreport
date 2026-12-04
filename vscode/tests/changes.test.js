const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs/promises");
const { join } = require("node:path");
const { tmpdir } = require("node:os");
const { ChangeStore } = require("../out/changes/store");
const { ChangeJournal } = require("../out/changes/journal");
const { changeSummary, snapshotPages } = require("../out/changes/summary");
const { hash, snapshot, sameContent, copy, validateManifest, MAX_SNAPSHOT_BYTES, RETENTION_MS } = require("../out/changes/model");
const fixture = require("../../tests/fixtures/change-ledger-v1.json");
const version = text => ({ bytes: text === null ? null : Buffer.from(text) });
const hexVersion = text => ({ bytes: text === null ? null : Buffer.from(text, "hex") });
const request = (id, path = "src/中文.txt", extra = {}) => ({ invocationId: id,
  fingerprint: hash(Buffer.from(id)), sessionId: "s", agentId: "agent", taskId: "task", toolCallId: "call_0",
  toolName: "write_file", path, pathKey: path, ...extra });

async function harness(t, quota) {
  const dir = await fs.mkdtemp(join(tmpdir(), "change-ledger-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const store = new ChangeStore(dir, fixture.rootIdentity, quota);
  return { dir, store, journal: new ChangeJournal(store), reopen: () => new ChangeStore(dir, fixture.rootIdentity, quota) };
}
async function apply(h, r, before, after) {
  const prepared = await h.journal.prepare(r, version(before), version(after));
  assert.equal(prepared.replay, false);
  assert.equal((await h.journal.settle(r.invocationId, version(after))).status, "applied");
  return prepared.operation.changeId;
}
async function action(h, id, kind, current, after, extra = {}) {
  const m = await h.store.load();
  const c = m.changes.find(c => c.status === "pending");
  const r = request(id, c.path, { action: kind, changeId: c.id, expectedRevision: c.revision, ...extra });
  await h.journal.prepare(r, version(current), version(after));
  return h.journal.settle(id, version(after));
}

for (const item of fixture.snapshots) {
  test(`共享契约字节快照：${item.name}`, async t => {
    const h = await harness(t);
    const after = { ...hexVersion(item.hex), charset: item.charset, bom: item.bom, attributes: { mode: "420" } };
    const prepared = await h.journal.prepare(request(item.name), version(null), after);
    const state = prepared.operation.after;
    assert.equal(state.exists, item.hex !== null);
    if ("sha256" in item) { assert.equal(state.sha256, item.sha256); }
    assert.deepEqual(await h.reopen().bytes(state), after.bytes);
    assert.deepEqual(await h.reopen().load(), await h.store.load());
    assert.equal(state.charset, item.hex === null ? null : item.charset);
    assert.equal(state.bom, item.bom);
    if (item.hex !== null) { assert.deepEqual(state.attributes, { mode: "420" }); }
  });
}
for (const item of fixture.recoveries) {
  test(`共享契约 prepared 重启核对：${item.name}`, async t => {
    const h = await harness(t);
    await h.journal.prepare(request(item.name), hexVersion(item.before), hexVersion(item.after));
    const recovered = new ChangeJournal(h.reopen());
    const outcomes = await recovered.recover(async path => {
      assert.equal(path, "src/中文.txt"); return hexVersion(item.current);
    });
    assert.equal(outcomes[0].status, item.status);
    assert.equal((await recovered.recover(async () => assert.fail())).length, 0);
    if (item.status === "recovery_conflict") {
      assert.deepEqual(await h.store.bytes(outcomes[0].observed), hexVersion(item.current).bytes);
      await assert.rejects(h.journal.prepare(request("retry"), hexVersion(item.current), version("x")), { code: "TOOL_RESULT_UNKNOWN" });
    }
  });
}

for (const sample of fixture.summaryCases) {
  test(`共享摘要契约：${sample.name}`, async t => {
    const h = await harness(t);
    await h.journal.prepare(request("edit"), version("before"), version("AI"));
    if (sample.name !== "prepared") {
      const observed = ["conflict", "keep_current"].includes(sample.name) ? "manual" : sample.name === "aborted" ? "before" : "AI";
      await h.journal.settle("edit", version(observed));
    }
    if (["keep", "undo"].includes(sample.name)) {
      await action(h, sample.name, sample.name, "AI", sample.name === "undo" ? "before" : "AI");
    } else if (sample.name === "keep_current") {
      const c = (await h.store.load()).changes[0];
      await h.journal.acceptCurrent(request("accept", c.path, { agentId: "user", action: "keep_current", changeId: c.id, expectedRevision: c.revision }), version("manual"));
    }
    const m = await h.store.load(), c = m.changes[0], result = changeSummary(m, "s");
    assert.deepEqual(result, { revision: sample.revision,
      changeSets: [{ id: c.changeSetId, revision: sample.revision, closed: sample.closed }],
      changes: [{ id: c.id, changeSetId: c.changeSetId, path: c.path, kind: "modified", status: sample.status,
        revision: sample.revision, addedLines: null, deletedLines: null }] });
    assert.deepEqual(changeSummary(m, "other"), { revision: sample.revision, changeSets: [], changes: [] });
    result.changes[0].path = "mutated";
    assert.equal(m.changes[0].path, "src/中文.txt");
  });
}
for (const count of fixture.summaryPageSizes) {
  test(`摘要分页边界：${count}`, () => {
    const summary = { revision: 9, changeSets: count ? [{ id: "set", revision: 9, closed: false }] : [],
      changes: Array.from({ length: count }, (_, i) => ({ id: `file-${i}`, changeSetId: "set", path: `src/${i}.txt`,
        kind: "modified", status: "pending", revision: 9, addedLines: null, deletedLines: null })) };
    const pages = snapshotPages(summary, "s", "snapshot");
    assert.equal(pages.length, Math.max(1, Math.ceil((count + summary.changeSets.length) / 100)));
    assert.deepEqual(pages.flatMap(p => p.changes), summary.changes);
    assert.deepEqual(pages.flatMap(p => p.changeSets), summary.changeSets);
    pages.forEach((p, i) => {
      assert.equal(p.page, i); assert.equal(p.last, i === pages.length - 1);
      assert.ok(p.changes.length + p.changeSets.length <= 100);
      assert.equal(p.sessionId, "s"); assert.equal(p.snapshotId, "snapshot");
    });
    if (count) { pages[0].changes[0].path = "changed"; assert.equal(summary.changes[0].path, "src/0.txt"); }
  });
}

async function reviewedManifest(h) {
  await apply(h, request("edit"), null, "AI");
  const initial = await h.store.load(), c = initial.changes[0];
  await action(h, "keep", "keep", "AI", "AI");
  const m = await h.store.load(), op = m.operations.at(-1);
  m.reviewActions = [{ actionId: "review", fingerprint: op.fingerprint, sessionId: "s", changeSetId: c.changeSetId,
    revision: initial.changeSets[0].revision, action: "keep", changeId: c.id, createdAt: op.preparedAt, completedAt: op.committedAt,
    items: [{ changeId: c.id, revision: c.revision, invocationId: op.invocationId, state: "succeeded", errorCode: null }] }];
  return m;
}
for (const sample of fixture.reviewContracts) {
  test(`共享审阅契约：${sample.name}`, async t => {
    const h = await harness(t), m = await reviewedManifest(h), a = m.reviewActions[0];
    Object.assign(a, sample.action); Object.assign(a.items[0], sample.item);
    if (sample.duplicateTarget) { a.items.push(copy(a.items[0])); }
    if (sample.duplicateAction || sample.shareInvocation) {
      const duplicate = copy(a); if (sample.shareInvocation) { duplicate.actionId = "another"; }
      m.reviewActions.push(duplicate);
    }
    if (sample.omitActions) { delete m.reviewActions; }
    if (sample.valid) { validateManifest(m, fixture.rootIdentity); }
    else { assert.throws(() => validateManifest(m, fixture.rootIdentity), { code: "CORRUPT_MANIFEST" }); }
  });
}
test("未完成审阅动作保护已关闭集合，结果持久化后才允许过期清理", async t => {
  const h = await harness(t), m = await reviewedManifest(h);
  m.reviewActions[0].completedAt = null; m.reviewActions[0].items[0].state = "waiting";
  m.revision++; await h.store.save(m);
  const future = Date.now() + RETENTION_MS + 1;
  const protectedManifest = await h.store.compact(future);
  assert.equal(protectedManifest.changes.length, 1); assert.equal(protectedManifest.reviewActions.length, 1);
  protectedManifest.reviewActions[0].completedAt = Date.now(); protectedManifest.reviewActions[0].items[0].state = "succeeded";
  protectedManifest.revision++; await h.store.save(protectedManifest);
  const compacted = await h.store.compact(future);
  assert.equal(compacted.reviewActions.length, 0); assert.equal(compacted.operations.length, 0); assert.equal(compacted.changes.length, 0);
});

test("同会话跨轮保留首基线，失败编辑不破坏上一成功快照，Undo 恢复原有脏改", async t => {
  const h = await harness(t);
  const id = await apply(h, request("a"), "用户未提交内容", "first");
  await apply(h, request("b", undefined, { taskId: "next-task" }), "first", "second");
  await h.journal.prepare(request("failed"), version("second"), version("not-written"));
  assert.equal((await h.journal.settle("failed", version("second"))).status, "aborted");
  let m = await h.store.load();
  assert.equal(m.changes.length, 1); assert.equal(m.changes[0].id, id);
  assert.deepEqual(await h.store.bytes(m.changes[0].before), Buffer.from("用户未提交内容"));
  assert.deepEqual(await h.store.bytes(m.changes[0].after), Buffer.from("second"));
  assert.deepEqual(m.changes[0].taskIds, ["task", "next-task"]);
  await action(h, "undo", "undo", "second", "用户未提交内容");
  m = await h.store.load(); assert.equal(m.changes[0].status, "undone"); assert.notEqual(m.changeSets[0].closedAt, null);
});

test("Keep 不产生文件写入，新编辑开启新基线，已保留条目不能 revert", async t => {
  const h = await harness(t);
  const first = await apply(h, request("a"), "original", "accepted");
  await action(h, "keep", "keep", "accepted", "accepted");
  const m = await h.store.load();
  assert.equal(m.changes[0].status, "kept");
  await assert.rejects(h.journal.prepare(request("bad-revert", undefined, { action: "revert", changeId: first,
    expectedRevision: m.changes[0].revision, revertsOperationId: "a" }), version("accepted"), version("original")), { code: "STALE_REVISION" });
  const second = await apply(h, request("b"), "accepted", "next");
  assert.notEqual(first, second);
  const latest = await h.store.load(); assert.equal(latest.changeSets.length, 2);
  assert.deepEqual(await h.store.bytes(latest.changes[1].before), Buffer.from("accepted"));
});

test("revert 仅逐次回退本会话最后成功编辑，用户 Undo 恢复完整基线", async t => {
  const h = await harness(t);
  await apply(h, request("a"), "original", "first");
  await apply(h, request("b"), "first", "second");
  await action(h, "revert-b", "revert", "second", "first", { revertsOperationId: "b" });
  const m = await h.store.load(); assert.equal(h.journal.lastEdit(m, m.changes[0].id).invocationId, "a");
  await action(h, "undo", "undo", "first", "original");
});

test("新增删除净零与空文件存在性不同，修改删除重建仍保留首基线", async t => {
  const h = await harness(t);
  assert.equal(sameContent(snapshot(null), snapshot(Buffer.alloc(0))), false);
  await apply(h, request("create"), null, "");
  await apply(h, request("delete"), "", null);
  assert.equal((await h.store.load()).changes[0].status, "net_zero");
  await apply(h, request("modify", "b"), "before", "after");
  await apply(h, request("delete-b", "b"), "after", null);
  await apply(h, request("recreate", "b"), null, "recreated");
  const c = (await h.store.load()).changes[1];
  assert.equal(c.kind, "modified"); assert.deepEqual(await h.store.bytes(c.before), Buffer.from("before"));
});

test("跨会话同路径拒绝，不同路径可继续；手工内容不吞入原基线", async t => {
  const h = await harness(t);
  await apply(h, request("a"), "before", "after");
  await assert.rejects(h.journal.prepare(request("other", undefined, { sessionId: "other" }), version("after"), version("next")),
    { code: "PENDING_CHANGE_OWNED_BY_OTHER_SESSION" });
  await apply(h, request("other-file", "other", { sessionId: "other" }), null, "allowed");
  await assert.rejects(h.journal.prepare(request("manual"), version("user-change"), version("next")), { code: "FILE_CHANGED" });
  const c = (await h.store.load()).changes[0];
  assert.equal(c.status, "conflict"); assert.deepEqual(await h.store.bytes(c.before), Buffer.from("before"));
});

test("幂等记录跨重启保留，prepared 阻止同路径重试，参数不匹配拒绝", async t => {
  const h = await harness(t), r = request("a");
  await h.journal.prepare(r, version(null), version("after"));
  const reopened = new ChangeJournal(h.reopen());
  assert.equal((await reopened.prepare(r, version(null), version("after"))).replay, true);
  await assert.rejects(reopened.prepare(request("b"), version(null), version("other")), { code: "TOOL_RESULT_UNKNOWN" });
  await reopened.settle("a", version("after"));
  assert.equal((await reopened.prepare(r, version(null), version("after"))).operation.status, "applied");
  await assert.rejects(reopened.prepare({ ...r, fingerprint: hash(Buffer.from("different")) }, version(null), version("after")), { code: "PROTOCOL_ERROR" });
  const rev = (await h.store.load()).revision;
  await reopened.settle("a", version("late-result"));
  assert.equal((await h.store.load()).revision, rev);
});

test("配额与单文件上限在写入前拒绝，旧快照及 manifest 不变", async t => {
  const h = await harness(t, 3);
  await apply(h, request("a"), null, "abc");
  const original = await fs.readFile(join(h.store.directory, "manifest.json"));
  await assert.rejects(h.journal.prepare(request("b"), version("abc"), version("def")), { code: "STORE_QUOTA_EXCEEDED" });
  assert.deepEqual(await fs.readFile(join(h.store.directory, "manifest.json")), original);
  await assert.rejects(h.journal.prepare(request("huge", "large"), version(null), { bytes: Buffer.alloc(MAX_SNAPSHOT_BYTES + 1) }), { code: "SNAPSHOT_TOO_LARGE" });
});

test("损坏 JSON、未知 schema、缺字段和缺失 blob 不清空账本", async t => {
  const h = await harness(t); await apply(h, request("a"), null, "abc");
  const path = join(h.store.directory, "manifest.json"), original = await fs.readFile(path);
  for (const corrupt of ["{", JSON.stringify({ schemaVersion: 99 }), original.toString().replace('"revision":2', '"revision":"2"')]) {
    await fs.writeFile(path, corrupt);
    await assert.rejects(h.reopen().load(), { code: "CORRUPT_MANIFEST" });
    assert.equal((await fs.readFile(path)).toString(), corrupt);
  }
  await fs.writeFile(path, original);
  await fs.unlink(join(h.store.directory, "blobs", hash(Buffer.from("abc"))));
  await assert.rejects(h.reopen().load(), { code: "CORRUPT_BLOB" });
  assert.deepEqual(await fs.readFile(path), original);
});

test("清理仅移除超过14天已关闭记录，未决与冲突证据保留", async t => {
  const h = await harness(t);
  await apply(h, request("old", "old"), null, "old");
  await action(h, "keep", "keep", "old", "old");
  await apply(h, request("pending", "pending"), null, "pending");
  const future = Date.now() + RETENTION_MS + 1;
  const m = await h.store.compact(future);
  assert.equal(m.changes.length, 1); assert.equal(m.changes[0].path, "pending");
  assert.deepEqual(await h.store.bytes(m.changes[0].after), Buffer.from("pending"));
  await assert.rejects(fs.stat(join(h.store.directory, "blobs", hash(Buffer.from("old")))), { code: "ENOENT" });
});

test("过期 revision 和 IO 失败不会覆盖此前成功日志", async t => {
  const h = await harness(t); await apply(h, request("a"), "before", "after");
  const m = await h.store.load();
  await assert.rejects(h.store.save(m), { code: "STALE_REVISION" });
  const path = join(h.store.directory, "blobs", hash(Buffer.from("blocked")));
  await fs.mkdir(path);
  await assert.rejects(h.journal.prepare(request("blocked"), version("after"), version("blocked")), { code: "CORRUPT_STORE_FILE" });
  assert.deepEqual(await h.store.load(), m);
});
