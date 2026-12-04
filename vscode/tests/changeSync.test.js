const test = require("node:test");
const assert = require("node:assert/strict");
const { ChangeSync, hasPendingChanges } = require("../out/changes/sync");
const fixture = require("../../tests/fixtures/change-ledger-v1.json");
const tick = () => new Promise(resolve => setImmediate(resolve));
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; };
const summary = (count = 0, revision = 1) => ({ revision, changeSets: count ? [{ id: "set", revision, closed: false }] : [],
  changes: Array.from({ length: count }, (_, i) => ({ id: `f${i}`, path: `src/${i}.txt`, changeSetId: "set", kind: "modified",
    status: "pending", revision, addedLines: null, deletedLines: null })) });
const ack = p => ({ ok: true, result: { received: true, complete: p.last, ...(p.last ? { revision: p.revision } : {}) } });

for (const count of fixture.summaryPageSizes) {
  test(`真实序列化分页同步及末页确认：${count}`, async () => {
    const source = summary(count), frames = [];
    const sync = new ChangeSync(async () => source, async p => { frames.push(JSON.parse(JSON.stringify(p))); return ack(p); }, () => true);
    assert.deepEqual(await sync.sync("s"), source);
    assert.equal(new Set(frames.map(p => p.snapshotId)).size, 1);
    assert.deepEqual(frames.flatMap(p => p.changes), source.changes);
    assert.equal(frames.at(-1).last, true);
  });
}

test("同会话快照串行，不同会话可独立同步，末页前不报告成功", async () => {
  const held = deferred(), frames = []; let reads = 0, done = false;
  const sync = new ChangeSync(async () => summary(101, ++reads), async p => {
    frames.push(p); if (frames.length === 1) { await held.promise; } return ack(p);
  }, () => true);
  const first = sync.sync("s").then(value => { done = true; return value; }), second = sync.sync("s");
  await tick(); assert.equal(done, false); assert.equal(reads, 1); assert.equal(frames.length, 1);
  await sync.sync("other"); assert.equal(done, false);
  held.resolve(); await first; await second;
  const own = frames.filter(p => p.sessionId === "s");
  assert.deepEqual(own.map(p => p.page), [0, 1, 0, 1]);
  assert.notEqual(own[0].snapshotId, own[2].snapshotId);
});

test("错误 ACK、超时和传输异常均拒绝，下一次重新生成完整快照", async () => {
  for (const bad of [() => ({ ok: false }), () => ({ ok: true, result: { received: false } }),
    () => ({ ok: true, result: { received: true, complete: true, revision: 99 } }),
    () => new Promise(() => {}), () => { throw new Error("断流"); }]) {
    let failed = true; const ids = [];
    const sync = new ChangeSync(async () => summary(), async p => { ids.push(p.snapshotId); return failed ? bad() : ack(p); }, () => true, 10);
    await assert.rejects(sync.sync("s")); failed = false;
    assert.equal((await sync.sync("s")).revision, 1); assert.notEqual(ids[0], ids[1]);
  }
});

test("断连后的迟到 ACK 不推进分页，新连接独立核对", async () => {
  let alive = true; const held = deferred(), frames = [];
  const sync = new ChangeSync(async () => summary(101), async p => { frames.push(p); await held.promise; return ack(p); }, () => alive);
  const pending = sync.sync("s"), rejected = assert.rejects(pending, { code: "REVIEW_DISCONNECTED" });
  await tick(); alive = false; held.resolve(); await rejected; assert.equal(frames.length, 1);
  await assert.rejects(sync.sync("s"), { code: "REVIEW_DISCONNECTED" });
  const replacement = new ChangeSync(async () => summary(101), async p => ack(p), () => true);
  assert.equal((await replacement.sync("s")).changes.length, 101);
});

test("读取账本失败不发送空快照，恢复后可重试；未决状态阻止历史删除", async () => {
  let failed = true, sent = 0;
  const sync = new ChangeSync(async () => { if (failed) { throw new Error("损坏账本"); } return summary(); }, async p => { sent++; return ack(p); }, () => true);
  await assert.rejects(sync.sync("s")); assert.equal(sent, 0); failed = false; await sync.sync("s");
  for (const item of fixture.summaryCases) {
    const data = summary(1); data.changes[0].status = item.status;
    assert.equal(hasPendingChanges(data), !item.closed);
  }
});
