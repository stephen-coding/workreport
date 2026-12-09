// The VS Code chrome table is the counterpart of IntelliJ's AgentBundle: both languages must
// carry the same keys, and the table must actually switch on the IDE display language.
// VS Code 界面文案表对应 IntelliJ 的 AgentBundle：两种语言的键必须一致，且要随 IDE 显示语言切换。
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
const strings = require("../out/strings");
Module._load = load;

test("中文与英文文案表键集合一致", () => {
  env.language = "zh-cn";
  const zh = strings.strings();
  env.language = "en-US";
  const en = strings.strings();
  assert.deepEqual(Object.keys(zh).sort(), Object.keys(en).sort());
  for (const [key, value] of Object.entries(zh)) {
    assert.ok(value.trim().length > 0, `zh missing text: ${key}`);
    assert.ok(en[key].trim().length > 0, `en missing text: ${key}`);
  }
});

test("界面语言为英文时切到英文表，否则保持中文", () => {
  env.language = "en-US";
  assert.equal(strings.englishUi(), true);
  assert.equal(strings.t("status.ready"), "Ready");
  assert.equal(strings.t("changes.title", 3), "Pending changes 3");
  assert.equal(strings.htmlLang(), "en");

  env.language = "zh-cn";
  assert.equal(strings.englishUi(), false);
  assert.equal(strings.t("status.ready"), "就绪");
  assert.equal(strings.t("changes.title", 3), "待处理变更 3");
  // The document language must follow the spoken language, not the install locale.
  // 文档语言要跟界面语言一致，而不是安装语言。
  assert.equal(strings.htmlLang(), "zh");
});

test("没有 env 的宿主与旧测试回落到中文", () => {
  const saved = env.language;
  env.language = undefined;
  assert.equal(strings.t("send"), "发送");
  env.language = saved;
});

test("占位符缺失时保留原文而不是输出 undefined", () => {
  env.language = "zh-cn";
  assert.equal(strings.t("status.teamOn"), "已启用团队：{0}");
});

// "All" must say how many files it covers; a bare "keep all" hides the scope.
// 「全部」必须写明覆盖多少个文件；光写「全部保留」看不出范围。
test("全部按钮带目标数量", () => {
  env.language = "zh-cn";
  assert.equal(strings.t("changes.keepAll.count", 3), "全部保留（3）");
  assert.equal(strings.t("changes.undoAll.count", 2), "全部撤销（2）");
  env.language = "en-US";
  assert.equal(strings.t("changes.keepAll.count", 3), "Keep all (3)");
  env.language = "zh-cn";
});
