// The delivery card must keep the three dimensions apart: a completed turn can be unverified,
// kept files can carry stale evidence, and unresolved calls never become a clean success.
// 交付卡必须把三个维度分开：正常结束可以是未验证的，已保留的文件可能带着过期证据，
// 未决调用永远不会变成干净的成功。
const test = require("node:test");
const assert = require("node:assert/strict");
const Module = require("node:module");
const load = Module._load;

const env = { language: "zh-cn" };
Module._load = function(name, ...args) {
  if (name === "vscode") {
    return { env };
  }
  return load.call(this, name, ...args);
};
const facts = require("../out/ui/deliveryFacts");
const strings = require("../out/strings");
Module._load = load;

const finish = (outcome, verification) => ({ outcome, verification, handoff: {} });
const check = (status, invalidation) => ({ status, invalidation });
const keys = row => row.segments.map(segment => segment.key);
const hasKey = (row, key) => keys(row).includes(key);

test("完成的回合没有检查记录时是未验证，不是通过", () => {
  const card = facts.deliveryCard(finish("completed", "unverified"), []);
  assert.equal(card.execution.segments[0].key, "delivery.exec.completed");
  assert.deepEqual(keys(card.verification), ["delivery.verify.none"]);
  assert.deepEqual(keys(card.review), ["delivery.review.none"]);
  assert.deepEqual(keys(card.unresolved), ["delivery.unresolved.none"]);
});

test("检查失败时部分完成不能被读成干净完成", () => {
  const payload = finish("partial", "failed");
  payload.handoff.checks = [check("failed", "")];
  const card = facts.deliveryCard(payload, []);
  assert.deepEqual(keys(card.verification), ["delivery.verify.failed"]);
  assert.equal(hasKey(card.execution, "delivery.exec.completed"), false, "执行维度不得读成完成");
  assert.equal(hasKey(card.execution, "delivery.exec.checksFailed"), true, "检查失败必须写在执行维度上");
});

test("已保留的文件不会掩盖过期证据", () => {
  const payload = finish("completed", "stale");
  payload.handoff.checks = [check("stale", "inputs-changed-during-check")];
  const card = facts.deliveryCard(payload, ["kept"]);
  assert.deepEqual(keys(card.review), ["delivery.review.kept"]);
  assert.equal(hasKey(card.verification, "delivery.verify.stale"), true);
  assert.equal(hasKey(card.verification, "delivery.verify.staleCount"), true);
});

test("取消的回合留下的新文件仍然显示为待审阅", () => {
  const card = facts.deliveryCard(finish("cancelled", "unverified"), ["pending", "pending"]);
  assert.equal(card.execution.segments[0].key, "delivery.exec.cancelled");
  assert.deepEqual(keys(card.review), ["delivery.review.pending"]);
  assert.deepEqual(card.review.segments[0].args, [2], "取消不等于撤销");
});

test("未知结果与成功文件并存时各自显形", () => {
  const payload = finish("interrupted", "unverified");
  payload.unresolved = ["inv-1"];
  const card = facts.deliveryCard(payload, ["kept", "conflict"]);
  assert.deepEqual(keys(card.review), ["delivery.review.conflict", "delivery.review.kept"]);
  assert.deepEqual(keys(card.unresolved), ["delivery.unresolved.count", "delivery.unresolved.hint"]);
  assert.deepEqual(card.unresolved.segments[0].args, [1]);
});

test("缺字段的结束事件不能声称任何结论", () => {
  const payload = {};
  assert.equal(facts.deliveryPresent(payload), false, "缺字段的结束事件不能被当成有结论");
  const card = facts.deliveryCard(payload, null);
  assert.deepEqual(keys(card.execution), ["delivery.exec.missing"]);
  assert.deepEqual(keys(card.review), ["delivery.review.unknown"]);
});

test("被跳过的检查按数量报告", () => {
  const payload = finish("completed", "unverified");
  payload.handoff.skippedChecks = [{ reason: "no profile" }];
  const card = facts.deliveryCard(payload, []);
  assert.deepEqual(keys(card.verification), ["delivery.verify.notRun"]);
  assert.deepEqual(card.verification.segments[0].args, [1]);
});

test("输入在检查期间变化时算失效而不是通过", () => {
  const payload = finish("completed", "passed");
  payload.handoff.checks = [check("passed", "inputs-changed-during-check")];
  const card = facts.deliveryCard(payload, []);
  assert.deepEqual(keys(card.verification), ["delivery.verify.staleCount"]);
});

// The webview renders these rows as sentences; the separator follows the UI language.
// webview 把每行拼成一句话，分隔符跟随界面语言。
test("交付行文案随界面语言拼成一句话", () => {
  env.language = "zh-cn";
  const payload = finish("completed", "unverified");
  payload.handoff.skippedChecks = [{ reason: "no profile" }, { reason: "no profile" }];
  const card = facts.deliveryCard(payload, ["pending", "kept"]);
  assert.equal(facts.rowText(card.execution, strings.t), "已完成");
  assert.equal(facts.rowText(card.verification, strings.t), "未执行 2 项检查");
  assert.equal(facts.rowText(card.review, strings.t), "待审阅 1，已保留 1");

  env.language = "en-US";
  assert.equal(facts.rowText(card.review, strings.t), "1 file(s) pending review, 1 kept");
  env.language = "zh-cn";
});

test("证据只点名失败的检查与未决调用", () => {
  const payload = finish("partial", "failed");
  payload.handoff.checks = [
    { status: "failed", label: "maven test", exitCode: 1 },
    { status: "passed", label: "lint", exitCode: 0 },
  ];
  payload.unresolved = ["call-7"];
  assert.equal(facts.deliveryEvidence(payload), "maven test (1) · call-7");
});
