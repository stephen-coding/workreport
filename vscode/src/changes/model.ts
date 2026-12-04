import { createHash } from "crypto";

export const SCHEMA_VERSION = 1;
export const MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024;
export const MAX_STORE_BYTES = 256 * 1024 * 1024;
export const RETENTION_MS = 14 * 24 * 60 * 60 * 1000;

export class ChangeError extends Error {
  constructor(readonly code: string, message: string) { super(`${code}: ${message}`); }
}

export interface FileState {
  exists: boolean;
  sha256: string | null;
  blobRef: string | null;
  byteLength: number;
  charset: string | null;
  bom: string;
  attributes: Record<string, string>;
}
export interface ChangeSet {
  schemaVersion: number;
  id: string;
  sessionId: string;
  projectRootIdentity: string;
  revision: number;
  createdAt: number;
  updatedAt: number;
  closedAt: number | null;
}
export interface FileChange {
  id: string;
  changeSetId: string;
  path: string;
  pathKey: string;
  kind: "created" | "modified" | "deleted";
  before: FileState;
  after: FileState;
  status: "pending" | "kept" | "undone" | "conflict" | "net_zero";
  operationIds: string[];
  taskIds: string[];
  lastTaskId: string;
  agentIds: string[];
  addedLines: number | null;
  deletedLines: number | null;
  conflictReason: string | null;
  revision: number;
  updatedAt: number;
}
export interface EditOperation {
  invocationId: string;
  fingerprint: string;
  changeId: string;
  changeSetId: string;
  path: string;
  pathKey: string;
  agentId: string;
  toolCallId: string;
  toolName: string;
  taskId: string;
  action: "edit" | "undo" | "revert" | "keep" | "keep_current";
  resolvedBy?: string | null;
  revertsOperationId: string | null;
  before: FileState;
  after: FileState;
  observed: FileState | null;
  preparedAt: number;
  committedAt: number | null;
  status: "prepared" | "applied" | "aborted" | "recovery_conflict";
}
export interface ReviewItem {
  changeId: string;
  revision: number;
  invocationId: string;
  state: "waiting" | "succeeded" | "conflict" | "failed";
  errorCode: string | null;
}
export interface ReviewAction {
  actionId: string;
  fingerprint: string;
  sessionId: string;
  changeSetId: string;
  revision: number;
  action: "keep" | "undo" | "keep_current";
  changeId: string | null;
  createdAt: number;
  completedAt: number | null;
  items: ReviewItem[];
}
export interface Manifest {
  schemaVersion: number;
  projectRootIdentity: string;
  revision: number;
  changeSets: ChangeSet[];
  changes: FileChange[];
  operations: EditOperation[];
  reviewActions?: ReviewAction[];
}

export function hash(bytes: Uint8Array): string { return createHash("sha256").update(bytes).digest("hex"); }
export function snapshot(bytes: Buffer | null, charset: string | null = null, bom = "",
  attributes: Record<string, string> = {}): FileState {
  if (bytes !== null && bytes.length > MAX_SNAPSHOT_BYTES) {
    throw new ChangeError("SNAPSHOT_TOO_LARGE", "文件快照超过 4 MiB，未执行写入。");
  }
  const sha256 = bytes === null ? null : hash(bytes);
  return { exists: bytes !== null, sha256, blobRef: sha256, byteLength: bytes?.length ?? 0,
    charset: bytes === null ? null : charset, bom: bytes === null ? "" : bom,
    attributes: bytes === null ? {} : { ...attributes } };
}
export function sameContent(a: FileState, b: FileState): boolean {
  return a.exists === b.exists && a.sha256 === b.sha256 && a.byteLength === b.byteLength;
}
export function unresolved(change: FileChange): boolean {
  return change.status === "pending" || change.status === "conflict";
}
export function unsettled(op: EditOperation): boolean {
  return op.status === "prepared" || (op.status === "recovery_conflict" && !op.resolvedBy);
}
export function allStates(manifest: Manifest): FileState[] {
  return [...manifest.changes, ...manifest.operations].flatMap(item => [item.before, item.after])
    .concat(manifest.operations.flatMap(op => op.observed === null ? [] : [op.observed]));
}
export function emptyManifest(root: string): Manifest {
  return { schemaVersion: SCHEMA_VERSION, projectRootIdentity: root, revision: 0,
    changeSets: [], changes: [], operations: [] };
}
export function copy<T>(value: T): T { return JSON.parse(JSON.stringify(value)) as T; }

// 两端共享严格的持久化契约；损坏或未知版本必须显式失败，不能重建空账本。
export function validateManifest(value: unknown, root: string): asserts value is Manifest {
  const invalid = (): never => { throw new ChangeError("CORRUPT_MANIFEST", "变更账本结构或引用无效，请保留数据并核对。"); };
  const object = (item: any): boolean => item !== null && typeof item === "object" && !Array.isArray(item);
  const text = (item: any): boolean => typeof item === "string" && item.length > 0;
  const count = (item: any): boolean => Number.isSafeInteger(item) && item >= 0;
  const strings = (items: any): boolean => Array.isArray(items) && items.every(text) && new Set(items).size === items.length;
  const path = (item: any): boolean => text(item) && !item.includes("\\") && !/[\x00-\x1f:]/.test(item)
    && item.split("/").every((part: string) => part !== "" && part !== "." && part !== "..");
  const state = (item: any): void => {
    if (!object(item) || typeof item.exists !== "boolean" || !count(item.byteLength)
      || item.byteLength > MAX_SNAPSHOT_BYTES || !object(item.attributes)
      || !Object.values(item.attributes).every(v => typeof v === "string")
      || !(item.charset === null || text(item.charset)) || typeof item.bom !== "string") { invalid(); }
    if (item.exists) {
      if (typeof item.sha256 !== "string" || !/^[a-f0-9]{64}$/.test(item.sha256) || item.blobRef !== item.sha256) { invalid(); }
    } else if (item.sha256 !== null || item.blobRef !== null || item.byteLength !== 0
      || item.charset !== null || item.bom !== "" || Object.keys(item.attributes).length !== 0) { invalid(); }
  };
  const m: any = value;
  if (!object(m) || m.schemaVersion !== SCHEMA_VERSION || m.projectRootIdentity !== root || !text(root)
    || !count(m.revision) || !Array.isArray(m.changeSets) || !Array.isArray(m.changes) || !Array.isArray(m.operations)) { invalid(); }
  const sets = new Map<string, any>();
  const sessions = new Set<string>();
  for (const s of m.changeSets) {
    if (!object(s) || s.schemaVersion !== SCHEMA_VERSION || !text(s.id) || sets.has(s.id)
      || !text(s.sessionId) || s.projectRootIdentity !== root || !count(s.revision) || s.revision > m.revision
      || !count(s.createdAt) || !count(s.updatedAt) || s.updatedAt < s.createdAt
      || !(s.closedAt === null || (count(s.closedAt) && s.closedAt >= s.createdAt))) { invalid(); }
    if (s.closedAt === null) {
      if (sessions.has(s.sessionId)) { invalid(); }
      sessions.add(s.sessionId);
    }
    sets.set(s.id, s);
  }
  const changes = new Map<string, any>();
  const owners = new Set<string>();
  for (const c of m.changes) {
    if (!object(c) || !text(c.id) || changes.has(c.id) || !sets.has(c.changeSetId)
      || !path(c.path) || !path(c.pathKey) || !["created", "modified", "deleted"].includes(c.kind)
      || !["pending", "kept", "undone", "conflict", "net_zero"].includes(c.status)
      || !strings(c.operationIds) || !strings(c.taskIds) || !strings(c.agentIds) || typeof c.lastTaskId !== "string"
      || !count(c.revision) || c.revision > m.revision || !count(c.updatedAt)
      || !(c.addedLines === null || count(c.addedLines)) || !(c.deletedLines === null || count(c.deletedLines))
      || !(c.conflictReason === null || text(c.conflictReason))) { invalid(); }
    state(c.before); state(c.after);
    if (unresolved(c)) {
      if (owners.has(c.pathKey) || sets.get(c.changeSetId).closedAt !== null) { invalid(); }
      owners.add(c.pathKey);
    }
    changes.set(c.id, c);
  }
  const operations = new Map<string, any>();
  for (const op of m.operations) {
    if (!object(op) || !text(op.invocationId) || operations.has(op.invocationId)
      || !/^[a-f0-9]{64}$/.test(op.fingerprint ?? "") || !changes.has(op.changeId)
      || changes.get(op.changeId).changeSetId !== op.changeSetId
      || changes.get(op.changeId).path !== op.path || changes.get(op.changeId).pathKey !== op.pathKey
      || !text(op.agentId) || !text(op.taskId) || typeof op.toolCallId !== "string" || !text(op.toolName)
      || !["edit", "undo", "revert", "keep", "keep_current"].includes(op.action)
      || !(op.resolvedBy === undefined || op.resolvedBy === null || text(op.resolvedBy))
      || !(op.revertsOperationId === null || text(op.revertsOperationId))
      || !["prepared", "applied", "aborted", "recovery_conflict"].includes(op.status)
      || !count(op.preparedAt) || !(op.committedAt === null || (count(op.committedAt) && op.committedAt >= op.preparedAt))
      || (op.status === "applied" && op.committedAt === null)) { invalid(); }
    state(op.before); state(op.after);
    if (op.observed !== null) { state(op.observed); }
    if (unsettled(op) && sets.get(op.changeSetId).closedAt !== null) { invalid(); }
    if (op.action === "keep_current" && (op.status !== "applied" || !sameContent(op.before, op.after))) { invalid(); }
    operations.set(op.invocationId, op);
  }
  for (const c of m.changes) {
    for (const id of c.operationIds) {
      if (operations.get(id)?.changeId !== c.id) { invalid(); }
    }
  }
  const actions = new Set<string>(), reviewInvocations = new Set<string>();
  if (m.reviewActions !== undefined && !Array.isArray(m.reviewActions)) { invalid(); }
  for (const a of m.reviewActions ?? []) {
    if (!object(a) || !text(a.actionId) || actions.has(a.actionId) || !/^[a-f0-9]{64}$/.test(a.fingerprint ?? "")
      || !sets.has(a.changeSetId) || sets.get(a.changeSetId).sessionId !== a.sessionId
      || !count(a.revision) || a.revision > m.revision || !["keep", "undo", "keep_current"].includes(a.action)
      || !(a.changeId === null || text(a.changeId)) || !count(a.createdAt)
      || !(a.completedAt === null || (count(a.completedAt) && a.completedAt >= a.createdAt))
      || !Array.isArray(a.items) || a.items.length === 0) { invalid(); }
    actions.add(a.actionId);
    const targets = new Set<string>();
    for (const item of a.items) {
      if (!object(item) || !changes.has(item.changeId) || changes.get(item.changeId).changeSetId !== a.changeSetId
        || targets.has(item.changeId) || !count(item.revision) || item.revision > a.revision
        || !text(item.invocationId) || reviewInvocations.has(item.invocationId)
        || !["waiting", "succeeded", "conflict", "failed"].includes(item.state)
        || !(item.errorCode === null || text(item.errorCode))
        || (["waiting", "succeeded"].includes(item.state) && item.errorCode !== null)
        || (["failed", "conflict"].includes(item.state) && !text(item.errorCode))
        || (a.completedAt !== null && item.state === "waiting")) { invalid(); }
      targets.add(item.changeId); reviewInvocations.add(item.invocationId);
      const op = operations.get(item.invocationId);
      if (op && (op.changeId !== item.changeId || op.action !== a.action || op.fingerprint !== a.fingerprint)) { invalid(); }
      if (item.state === "succeeded" && op?.status !== "applied") { invalid(); }
    }
    if (a.action === "keep_current" && a.changeId === null) { invalid(); }
    if (a.changeId !== null && (a.items.length !== 1 || a.items[0].changeId !== a.changeId)) { invalid(); }
  }
  for (const op of m.operations) {
    if (op.resolvedBy != null) {
      const resolution = operations.get(op.resolvedBy);
      if (op.status !== "recovery_conflict" || resolution?.action !== "keep_current" || resolution.status !== "applied"
        || resolution.changeId !== op.changeId || changes.get(op.changeId).status !== "kept") { invalid(); }
    }
    if (!changes.get(op.changeId).operationIds.includes(op.invocationId)) { invalid(); }
    if (op.revertsOperationId !== null && (operations.get(op.revertsOperationId)?.changeId !== op.changeId
      || operations.get(op.revertsOperationId)?.status !== "applied")) { invalid(); }
  }
}
