import { promises as fs } from "fs";
import { dirname, join, resolve } from "path";
import { TextDecoder } from "util";
import { randomUUID } from "crypto";
import { samePath } from "./files";
import { allStates, ChangeError, copy, emptyManifest, FileState, hash, Manifest,
  MAX_SNAPSHOT_BYTES, MAX_STORE_BYTES, RETENTION_MS, unsettled, validateManifest } from "./model";

const MAX_MANIFEST_BYTES = 16 * 1024 * 1024;

// 只保存本地原始字节，不接触项目文件；调用者仍需通过项目执行队列提交。
export class ChangeStore {
  readonly directory: string;
  private tail: Promise<unknown> = Promise.resolve();
  constructor(dataDir: string, readonly rootIdentity: string, private readonly quota = MAX_STORE_BYTES) {
    this.directory = join(resolve(dataDir), "changes-v1");
  }

  private serial<T>(work: () => Promise<T>): Promise<T> {
    const next = this.tail.then(work);
    this.tail = next.catch(() => undefined);
    return next;
  }

  load(): Promise<Manifest> { return this.serial(() => this.readManifest()); }

  save(next: Manifest, blobs: ReadonlyMap<string, Buffer> = new Map()): Promise<Manifest> {
    // 冻结调用方参数，避免排队期间被修改。
    const frozen = copy(next);
    const bytes = new Map([...blobs].map(([key, value]) => [key, Buffer.from(value)]));
    return this.serial(() => this.commit(frozen, bytes));
  }

  bytes(state: FileState): Promise<Buffer | null> {
    const frozen = copy(state);
    return this.serial(async () => { await this.initialize(); return this.readBlob(frozen); });
  }

  private async readBlob(state: FileState): Promise<Buffer | null> {
    if (!state.exists) { return null; }
    if (!state.blobRef || !/^[a-f0-9]{64}$/.test(state.blobRef) || state.sha256 !== state.blobRef) {
      throw new ChangeError("CORRUPT_BLOB", "快照引用无效。");
    }
    const bytes = await this.regularBytes(join(this.directory, "blobs", state.blobRef), MAX_SNAPSHOT_BYTES);
    if (bytes === null || bytes.length !== state.byteLength || hash(bytes) !== state.sha256) {
      throw new ChangeError("CORRUPT_BLOB", `快照缺失或校验失败：${state.blobRef}`);
    }
    return bytes;
  }

  compact(now = Date.now()): Promise<Manifest> {
    return this.serial(async () => {
      const current = await this.readManifest();
      const expired = new Set(current.changeSets.filter(set => set.closedAt !== null
        && set.closedAt <= now - RETENTION_MS).map(set => set.id));
      // 即使上层错误地关闭集合，也不能清理未决证据。
      for (const change of current.changes) {
        if (["pending", "conflict"].includes(change.status)) { expired.delete(change.changeSetId); }
      }
      for (const op of current.operations) {
        if (unsettled(op)) { expired.delete(op.changeSetId); }
      }
      for (const action of current.reviewActions ?? []) {
        if (action.completedAt === null) { expired.delete(action.changeSetId); }
      }
      if (expired.size === 0) { await this.collect(current); return current; }
      const next: Manifest = { ...current, revision: current.revision + 1,
        changeSets: current.changeSets.filter(set => !expired.has(set.id)),
        changes: current.changes.filter(change => !expired.has(change.changeSetId)),
        operations: current.operations.filter(op => !expired.has(op.changeSetId)),
        reviewActions: current.reviewActions?.filter(action => !expired.has(action.changeSetId)) };
      const saved = await this.commit(next, new Map());
      await this.collect(saved);
      return saved;
    });
  }

  private async initialize(): Promise<void> {
    await fs.mkdir(this.directory, { recursive: true, mode: 0o700 });
    await this.checkDirectory(this.directory);
    await fs.mkdir(join(this.directory, "blobs"), { mode: 0o700 }).catch(error => {
      if ((error as NodeJS.ErrnoException).code !== "EEXIST") { throw error; }
    });
    await this.checkDirectory(join(this.directory, "blobs"));
  }

  private async checkDirectory(path: string): Promise<void> {
    const stat = await fs.lstat(path);
    if (!stat.isDirectory() || stat.isSymbolicLink() || !samePath(await fs.realpath(path), path)) {
      throw new ChangeError("UNSAFE_STORE_PATH", "快照目录不能是符号链接或重定向目录。");
    }
    // POSIX 使用用户私有权限；Windows 继承用户数据目录 ACL，不伪造 POSIX 保证。
    if (process.platform !== "win32") { await fs.chmod(path, 0o700); }
  }

  private async regularBytes(path: string, limit: number): Promise<Buffer | null> {
    try {
      const stat = await fs.lstat(path);
      if (!stat.isFile() || stat.isSymbolicLink() || stat.size > limit) {
        throw new ChangeError("CORRUPT_STORE_FILE", "账本文件类型或大小无效。");
      }
      const handle = await fs.open(path, "r");
      try {
        const buffer = Buffer.alloc(Math.min(stat.size + 1, limit + 1));
        let length = 0;
        while (length < buffer.length) {
          const read = await handle.read(buffer, length, buffer.length - length, null);
          if (read.bytesRead === 0) { break; }
          length += read.bytesRead;
        }
        if (length > stat.size || length > limit) { throw new ChangeError("CORRUPT_STORE_FILE", "账本文件在读取期间扩容。"); }
        return buffer.subarray(0, length);
      } finally { await handle.close(); }
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code === "ENOENT") { return null; }
      throw error;
    }
  }

  private async readManifest(): Promise<Manifest> {
    await this.initialize();
    const raw = await this.regularBytes(join(this.directory, "manifest.json"), MAX_MANIFEST_BYTES);
    if (raw === null) {
      if (await this.regularBytes(join(this.directory, "initialized"), 0) !== null
        || (await fs.readdir(join(this.directory, "blobs"))).length > 0) {
        throw new ChangeError("MISSING_MANIFEST", "账本索引缺失，现有快照已保留，不能重新初始化。");
      }
      return emptyManifest(this.rootIdentity);
    }
    let manifest: unknown;
    try { manifest = JSON.parse(new TextDecoder("utf8", { fatal: true }).decode(raw)); }
    catch { throw new ChangeError("CORRUPT_MANIFEST", "账本 JSON 损坏，未清空记录。"); }
    validateManifest(manifest, this.rootIdentity);
    const checked = new Set<string>();
    for (const state of allStates(manifest)) {
      if (!state.exists) { continue; }
      const key = `${state.blobRef}:${state.byteLength}`;
      if (!checked.has(key)) { await this.readBlob(state); checked.add(key); }
    }
    return manifest;
  }

  private async commit(next: Manifest, blobs: ReadonlyMap<string, Buffer>): Promise<Manifest> {
    const current = await this.readManifest();
    validateManifest(next, this.rootIdentity);
    if (next.revision !== current.revision + 1) {
      throw new ChangeError("STALE_REVISION", "变更记录已更新，请刷新后重试。");
    }
    const encoded = Buffer.from(JSON.stringify(next), "utf8");
    if (encoded.length > MAX_MANIFEST_BYTES) { throw new ChangeError("STORE_QUOTA_EXCEEDED", "账本元数据超过上限。"); }
    const refs = new Map<string, FileState>();
    for (const state of [...allStates(current), ...allStates(next)]) {
      if (!state.exists) { continue; }
      if (refs.has(state.blobRef!) && refs.get(state.blobRef!)!.byteLength !== state.byteLength) {
        throw new ChangeError("CORRUPT_BLOB", "同一快照引用的长度不一致。");
      }
      refs.set(state.blobRef!, state);
    }
    const total = [...refs.values()].reduce((sum, state) => sum + state.byteLength, 0);
    if (total > this.quota) { throw new ChangeError("STORE_QUOTA_EXCEEDED", "快照预算不足，请先处理旧变更。"); }
    for (const [ref, state] of refs) {
      const staged = blobs.get(ref);
      if (staged !== undefined) {
        if (staged.length !== state.byteLength || hash(staged) !== ref) {
          throw new ChangeError("CORRUPT_BLOB", "待保存快照与引用不一致。");
        }
      } else { await this.readBlob(state); }
    }
    // 仅清理旧 manifest 与新 manifest 都不引用的孤立 blob，失败时旧记录仍完整。
    await this.collect(current, new Set(refs.keys()));
    for (const [ref, state] of refs) {
      const staged = blobs.get(ref);
      if (staged === undefined) { continue; }
      const path = join(this.directory, "blobs", ref);
      if (await this.regularBytes(path, MAX_SNAPSHOT_BYTES) !== null) { await this.readBlob(state); }
      else { await this.atomicWrite(path, staged); }
    }
    await this.atomicWrite(join(this.directory, "manifest.json"), encoded);
    if (await this.regularBytes(join(this.directory, "initialized"), 0) === null) {
      await this.atomicWrite(join(this.directory, "initialized"), Buffer.alloc(0));
    }
    return copy(next);
  }

  private async collect(manifest: Manifest, extra = new Set<string>()): Promise<void> {
    const refs = new Set([...extra, ...allStates(manifest).filter(s => s.exists).map(s => s.blobRef!)]);
    const directory = join(this.directory, "blobs");
    for (const entry of await fs.readdir(directory, { withFileTypes: true })) {
      if (/^[a-f0-9]{64}$/.test(entry.name) && entry.isFile() && !entry.isSymbolicLink() && !refs.has(entry.name)) {
        await fs.unlink(join(directory, entry.name));
      }
    }
  }

  private async atomicWrite(path: string, bytes: Buffer): Promise<void> {
    const temporary = `${path}.${randomUUID()}.tmp`;
    try {
      const handle = await fs.open(temporary, "wx", 0o600);
      try { await handle.writeFile(bytes); await handle.sync(); }
      finally { await handle.close(); }
      await fs.rename(temporary, path);
      if (process.platform !== "win32") {
        const directory = await fs.open(dirname(path), "r");
        try { await directory.sync(); } finally { await directory.close(); }
      }
    } finally {
      await fs.unlink(temporary).catch(error => {
        if ((error as NodeJS.ErrnoException).code !== "ENOENT") { throw error; }
      });
    }
  }
}
