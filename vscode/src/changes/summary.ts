import { ChangeError, FileChange, Manifest, unsettled, validateManifest } from "./model";

export const REVIEW_CAPABILITY = "change-review-v1";
export const MAX_SUMMARY_ITEMS = 10000;
export const SUMMARY_PAGE_SIZE = 100;
export interface SetSummary { id: string; revision: number; closed: boolean }
export interface FileSummary {
  id: string;
  changeSetId: string;
  path: string;
  kind: FileChange["kind"];
  status: FileChange["status"] | "prepared" | "recovery_conflict";
  revision: number;
  addedLines: number | null;
  deletedLines: number | null;
}
export interface ReviewSummary { revision: number; changeSets: SetSummary[]; changes: FileSummary[] }
export interface SummaryPage extends ReviewSummary { sessionId: string; snapshotId: string; page: number; last: boolean }

// 仅从已校验的账本提取白名单字段；不把路径键、哈希、blob 或全文发给 Core。
export function changeSummary(manifest: Manifest, sessionId: string): ReviewSummary {
  validateManifest(manifest, manifest.projectRootIdentity);
  const changeSets = manifest.changeSets.filter(s => s.sessionId === sessionId)
    .map(s => ({ id: s.id, revision: s.revision, closed: s.closedAt !== null }));
  const ids = new Set(changeSets.map(s => s.id));
  const uncertain = new Map<string, "prepared" | "recovery_conflict">();
  for (const op of manifest.operations) {
    if (ids.has(op.changeSetId) && unsettled(op)) {
      if (op.status === "prepared" || !uncertain.has(op.changeId)) {
        uncertain.set(op.changeId, op.status as "prepared" | "recovery_conflict");
      }
    }
  }
  const changes: FileSummary[] = manifest.changes.filter(c => ids.has(c.changeSetId)).map(c => ({
    id: c.id, changeSetId: c.changeSetId, path: c.path, kind: c.kind,
    status: uncertain.get(c.id) ?? c.status, revision: c.revision,
    addedLines: c.addedLines, deletedLines: c.deletedLines,
  }));
  if (changeSets.length + changes.length > MAX_SUMMARY_ITEMS) {
    throw new ChangeError("REVIEW_SUMMARY_TOO_LARGE", "变更摘要超过同步上限，请处理旧记录后重试。");
  }
  const order = (a: { id: string }, b: { id: string }): number => a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
  return { revision: manifest.revision, changeSets: changeSets.sort(order), changes: changes.sort(order) };
}

export function snapshotPages(summary: ReviewSummary, sessionId: string, snapshotId: string): SummaryPage[] {
  const pages: SummaryPage[] = [];
  let s = 0, c = 0;
  do {
    const changeSets = summary.changeSets.slice(s, s + SUMMARY_PAGE_SIZE).map(row => ({ ...row }));
    s += changeSets.length;
    const changes = summary.changes.slice(c, c + SUMMARY_PAGE_SIZE - changeSets.length).map(row => ({ ...row }));
    c += changes.length;
    pages.push({ sessionId, snapshotId, revision: summary.revision, page: pages.length,
      last: s === summary.changeSets.length && c === summary.changes.length, changeSets, changes });
  } while (s < summary.changeSets.length || c < summary.changes.length);
  return pages;
}
