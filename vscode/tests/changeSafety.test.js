const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs/promises");
const { join } = require("node:path");
const { tmpdir } = require("node:os");
const { SafeFiles, ReadVersions } = require("../out/changes/files");
const { decodeText, encodeText } = require("../out/changes/text");
const { snapshot } = require("../out/changes/model");
const fixture = require("../../tests/fixtures/change-ledger-v1.json");

for (const item of fixture.snapshots.filter(item => item.hex !== null)) {
  test(`共享编码适配：${item.name}`, () => {
    const bytes = Buffer.from(item.hex, "hex"), decoded = decodeText(bytes);
    assert.equal(decoded.charset, item.charset); assert.equal(decoded.bom, item.bom);
    assert.deepEqual(encodeText(decoded.text, decoded), bytes);
    const changed = decoded.text.replace("中", "文");
    assert.equal(decodeText(encodeText(changed, decoded)).text, changed);
    if (decoded.text.includes("\r\n")) { assert.equal(changed.endsWith("\r\n"), true); }
  });
}
test("二进制、损坏 BOM、不能无损编码的字符均拒绝", () => {
  for (const hex of ["0061", "fffe00", "feffd800", "efbbbfff", "ff"]) {
    assert.throws(() => decodeText(Buffer.from(hex, "hex")));
  }
  assert.throws(() => encodeText("😀", { charset: "GBK", bom: "" }), { code: "UNENCODABLE_TEXT" });
  assert.throws(() => encodeText("\ud800"), { code: "UNENCODABLE_TEXT" });
  assert.deepEqual(encodeText("新文件"), Buffer.from("新文件", "utf8"));
  for (const text of ["\0", "hello\u0007", "\u000b", "\u001f"]) {
    assert.throws(() => encodeText(text), { code: "BINARY_FILE" });
  }
  assert.deepEqual(encodeText("\t\n\r\f"), Buffer.from("\t\n\r\f"));
});

test("真实祖先检查拒绝越界、目录、设备名、junction 和硬链接", async t => {
  const dir = await fs.mkdtemp(join(tmpdir(), "safe-files-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const root = join(dir, "project"), outside = join(dir, "outside");
  await fs.mkdir(root); await fs.mkdir(outside); await fs.writeFile(join(outside, "secret"), "original");
  const files = await SafeFiles.open(root);
  const target = await files.resolve("new/中文.txt");
  assert.equal(target.path, "new/中文.txt"); assert.equal((await files.read(target.path)).bytes, null);
  await fs.mkdir(join(root, "directory"));
  for (const path of ["../outside/secret", outside, ".", "directory", "a:stream", "NUL.txt", "name.", "name "]) {
    await assert.rejects(files.resolve(path), { code: "UNSAFE_PATH" });
  }
  await fs.symlink(outside, join(root, "redirect"), process.platform === "win32" ? "junction" : "dir");
  await assert.rejects(files.resolve("redirect/secret"), { code: "UNSAFE_PATH" });
  await fs.link(join(outside, "secret"), join(root, "hardlink"));
  await assert.rejects(files.read("hardlink"), { code: "UNSAFE_PATH" });
  await fs.writeFile(join(root, "ordinary"), "safe");
  assert.deepEqual((await files.read("ordinary")).bytes, Buffer.from("safe"));
  assert.equal(await fs.readFile(join(outside, "secret"), "utf8"), "original");
});

test("根目录被替换为 junction 时连尚不存在的子路径也拒绝", async t => {
  const dir = await fs.mkdtemp(join(tmpdir(), "safe-root-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const root = join(dir, "project"), outside = join(dir, "outside");
  await fs.mkdir(root); await fs.mkdir(outside);
  const files = await SafeFiles.open(root);
  await fs.rename(root, join(dir, "original"));
  await fs.symlink(outside, root, process.platform === "win32" ? "junction" : "dir");
  await assert.rejects(files.resolve("new/a"), { code: "UNSAFE_PATH" });
});

test("Windows 大小写别名使用同一路径键", { skip: process.platform !== "win32" }, async t => {
  const dir = await fs.mkdtemp(join(tmpdir(), "safe-case-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  await fs.writeFile(join(dir, "Mixed.txt"), "original");
  const files = await SafeFiles.open(dir.toUpperCase());
  assert.equal((await files.resolve("Mixed.txt")).pathKey, (await files.resolve("MIXED.TXT")).pathKey);
  assert.equal((await files.read("mixed.TXT")).bytes.toString(), "original");
});

for (const change of ["replace", "delete"]) {
  test(`读取中路径被 ${change} 不会返回旧句柄的内容`, async t => {
    const dir = await fs.mkdtemp(join(tmpdir(), "safe-race-"));
    t.after(() => fs.rm(dir, { recursive: true, force: true }));
    const path = join(dir, "a"); await fs.writeFile(path, "old");
    const files = await SafeFiles.open(dir), open = fs.open;
    const mocked = t.mock.method(fs, "open", async (...args) => {
      const handle = await open(...args), read = handle.read.bind(handle);
      let changed = false;
      handle.read = async (...values) => {
        const result = await read(...values);
        if (!changed) {
          changed = true;
          await fs.rename(path, join(dir, "old"));
          if (change === "replace") { await fs.writeFile(path, "new"); }
        }
        return result;
      };
      return handle;
    });
    try { await assert.rejects(files.read("a"), { code: "FILE_CHANGED" }); }
    finally { mocked.mock.restore(); }
  });
}

test("读取凭证按任务和成员隔离，外部修改删除与错误 expected_hash 被拦截", () => {
  const versions = new ReadVersions(), before = snapshot(Buffer.from("a")), after = snapshot(Buffer.from("b"));
  assert.throws(() => versions.check("task", "agent", "a", before), { code: "READ_REQUIRED" });
  versions.remember("task", "agent", "a", before);
  versions.check("task", "agent", "a", before);
  assert.throws(() => versions.check("task", "other-agent", "a", before), { code: "READ_REQUIRED" });
  assert.throws(() => versions.check("other-task", "agent", "a", before), { code: "READ_REQUIRED" });
  assert.throws(() => versions.check("task", "agent", "a", after), { code: "FILE_CHANGED" });
  assert.throws(() => versions.check("task", "agent", "a", snapshot(null)), { code: "FILE_CHANGED" });
  assert.throws(() => versions.check("task", "agent", "a", before, "bad"), { code: "FILE_CHANGED" });
  versions.check("other-task", "agent", "a", before, before.sha256);
  versions.remember("task", "agent", "a", after); versions.check("task", "agent", "a", after);
  versions.check("task", "agent", "new", snapshot(null));
  versions.forgetTask("task");
  assert.throws(() => versions.check("task", "agent", "a", after), { code: "READ_REQUIRED" });
});
