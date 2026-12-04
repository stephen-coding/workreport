import { constants, promises as fs } from "fs";
import { isAbsolute, relative, resolve, sep } from "path";
import { ChangeError, copy, FileState, MAX_SNAPSHOT_BYTES, sameContent } from "./model";
import { FileVersion } from "./journal";

export interface SafePath { absolute: string; path: string; pathKey: string }
export const samePath = (left: string, right: string): boolean => process.platform === "win32"
  ? resolve(left).toLowerCase() === resolve(right).toLowerCase() : resolve(left) === resolve(right);

export class SafeFiles {
  private constructor(readonly root: string, private readonly configuredRoot: string) {}
  static async open(root: string): Promise<SafeFiles> {
    const configured = resolve(root), real = await fs.realpath(configured);
    if (!(await fs.stat(real)).isDirectory()) { throw new ChangeError("UNSAFE_PATH", "项目根目录无效。"); }
    return new SafeFiles(real, configured);
  }
  async resolve(raw: string): Promise<SafePath> {
    const root = await fs.lstat(this.root);
    if (!root.isDirectory() || root.isSymbolicLink() || !samePath(await fs.realpath(this.root), this.root)
      || !samePath(await fs.realpath(this.configuredRoot), this.root)) {
      throw new ChangeError("UNSAFE_PATH", "项目根目录已被替换或重定向。");
    }
    if (!raw || /[\x00-\x1f]/.test(raw)) { throw new ChangeError("UNSAFE_PATH", "文件路径无效。"); }
    const candidate = resolve(this.configuredRoot, raw);
    let local = relative(this.configuredRoot, candidate);
    if (isAbsolute(raw) && !this.inside(local)) { local = relative(this.root, candidate); }
    if (!this.inside(local) || local === "") { throw new ChangeError("UNSAFE_PATH", "路径越界或指向项目根目录。"); }
    const parts = local.split(sep);
    for (const part of parts) {
      if (part.includes(":") || /[. ]$/.test(part) || /^(con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\.|$)/i.test(part)) {
        throw new ChangeError("UNSAFE_PATH", "路径含设备名、数据流或非规范名称。");
      }
    }
    let path = this.root;
    for (let index = 0; index < parts.length; index++) {
      path = resolve(path, parts[index]);
      try {
        const stat = await fs.lstat(path);
        if (stat.isSymbolicLink() || !samePath(await fs.realpath(path), path)
          || (index < parts.length - 1 ? !stat.isDirectory() : !stat.isFile())) {
          throw new ChangeError("UNSAFE_PATH", "拒绝符号链接、junction、目录或特殊文件路径。");
        }
        if (index === parts.length - 1 && stat.nlink > 1) {
          throw new ChangeError("UNSAFE_PATH", "拒绝可能修改其他路径内容的硬链接文件。");
        }
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code !== "ENOENT") { throw error; }
      }
    }
    const display = parts.join("/");
    return { absolute: path, path: display, pathKey: process.platform === "win32" ? display.toLowerCase() : display };
  }
  async read(raw: string): Promise<FileVersion> {
    const safe = await this.resolve(raw);
    let handle, existed = false;
    try {
      await fs.lstat(safe.absolute); existed = true;
      handle = await fs.open(safe.absolute, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0));
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code === "ENOENT") {
        if (existed) { throw new ChangeError("FILE_CHANGED", "文件在读取期间被删除，请重新读取。"); }
        return { bytes: null };
      }
      throw error;
    }
    try {
      const stat = await handle.stat();
      if (!stat.isFile() || stat.nlink > 1) { throw new ChangeError("UNSAFE_PATH", "目标不是独立的普通文件。"); }
      if (stat.size > MAX_SNAPSHOT_BYTES) { throw new ChangeError("SNAPSHOT_TOO_LARGE", "文件超过 4 MiB。"); }
      const buffer = Buffer.alloc(stat.size + 1);
      let length = 0;
      while (length < buffer.length) {
        const result = await handle.read(buffer, length, buffer.length - length, null);
        if (result.bytesRead === 0) { break; }
        length += result.bytesRead;
      }
      await this.resolve(raw);
      let after;
      try { after = await fs.lstat(safe.absolute); }
      catch (error) {
        if ((error as NodeJS.ErrnoException).code === "ENOENT") { throw new ChangeError("FILE_CHANGED", "文件在读取期间被删除。"); }
        throw error;
      }
      if (length !== stat.size || after.size !== stat.size || after.mtimeMs !== stat.mtimeMs
        || after.ino !== stat.ino || after.dev !== stat.dev) {
        throw new ChangeError("FILE_CHANGED", "文件在读取期间发生变化，请重新读取。");
      }
      return { bytes: buffer.subarray(0, length), attributes: process.platform === "win32"
        ? { readonly: String((stat.mode & 0o200) === 0) } : { mode: String(stat.mode & 0o777) } };
    } finally { await handle.close(); }
  }
  private inside(local: string): boolean { return !isAbsolute(local) && local !== ".." && !local.startsWith(`..${sep}`); }
}

// 读取凭证按本轮具体代理隔离，不让一个成员的读取授权另一个成员覆盖文件。
export class ReadVersions {
  private readonly entries = new Map<string, { taskId: string; state: FileState }>();
  private key(taskId: string, agentId: string, pathKey: string): string { return JSON.stringify([taskId, agentId, pathKey]); }
  remember(taskId: string, agentId: string, pathKey: string, state: FileState): void {
    this.entries.set(this.key(taskId, agentId, pathKey), { taskId, state: copy(state) });
  }
  check(taskId: string, agentId: string, pathKey: string, current: FileState, expectedHash?: string): void {
    const known = this.entries.get(this.key(taskId, agentId, pathKey))?.state;
    if (expectedHash !== undefined) {
      if (!/^[a-f0-9]{64}$/.test(expectedHash) || !current.exists || current.sha256 !== expectedHash) {
        throw new ChangeError("FILE_CHANGED", "expected_hash 与当前文件不一致，请重新读取。");
      }
    } else if (current.exists && !known) {
      throw new ChangeError("READ_REQUIRED", "修改已有文件前必须由当前代理重新 read_file。");
    } else if (known && !sameContent(known, current)) {
      throw new ChangeError("FILE_CHANGED", "文件已偏离本代理最近读取或成功编辑的版本。");
    }
  }
  forgetTask(taskId: string): void {
    for (const [key, value] of this.entries) { if (value.taskId === taskId) { this.entries.delete(key); } }
  }
}
