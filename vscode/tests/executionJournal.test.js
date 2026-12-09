const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs/promises");
const { join } = require("node:path");
const { tmpdir } = require("node:os");
const { DISPATCHED, ExecutionJournal } = require("../out/executionJournal");

const identity = { invocationId: "inv1", taskId: "t1", sessionId: "s1" };

// R03: the intent is a precondition, not just evidence. An unwritable journal
// must refuse the launch instead of running blind.
// 意图是前置条件而不是事后证据：写不进就必须拒绝启动，而不是盲跑。
test("意图在启动前可见，并与终态合并", async t => {
  const dir = await fs.mkdtemp(join(tmpdir(), "journal-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const journal = new ExecutionJournal(dir);
  assert.equal(journal.intent(identity, { command: "mvn -q test", env: { SECRET: "x" } }), true);
  const unresolved = journal.unresolved();
  assert.equal(unresolved.length, 1);
  assert.equal(unresolved[0].invocationId, "inv1");
  assert.equal(unresolved[0].state, DISPATCHED);
  // The journal records only variable names, never values.
  const raw = await fs.readFile(journal.file, "utf8");
  assert.match(raw, /SECRET/);
  assert.doesNotMatch(raw, /"x"/);
  journal.settle(identity, "succeeded", 0, []);
  assert.deepEqual(journal.unresolved(), []);
});

test("写不进日志时意图返回 false，调用方必须拒绝启动", async t => {
  const dir = await fs.mkdtemp(join(tmpdir(), "journal-blocked-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  // A plain file where the journal directory should be makes every append fail.
  const blocker = join(dir, "blocked");
  await fs.writeFile(blocker, "not a directory");
  const journal = new ExecutionJournal(blocker);
  assert.equal(journal.intent(identity), false);
  assert.deepEqual(journal.unresolved(), []);
});

test("没有调用 ID 时不写记录，也不阻断", async t => {
  const dir = await fs.mkdtemp(join(tmpdir(), "journal-empty-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const journal = new ExecutionJournal(dir);
  assert.equal(journal.intent({ invocationId: "" }), true);
  assert.deepEqual(journal.unresolved(), []);
});
