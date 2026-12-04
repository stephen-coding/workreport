import { randomUUID } from "crypto";
import { ChangeError } from "./model";
import { ReviewSummary, snapshotPages, SummaryPage } from "./summary";

// 每个连接独立持有；同会话的完整快照不能交错，失败不毒化后续同步。
export class ChangeSync {
  private readonly tails = new Map<string, Promise<ReviewSummary>>();
  constructor(private readonly source: (sessionId: string) => Promise<ReviewSummary>,
    private readonly send: (page: SummaryPage) => Promise<{ ok?: boolean; result?: Record<string, unknown> }>,
    private readonly alive: () => boolean, private readonly timeoutMs = 10000) {}

  sync(sessionId: string): Promise<ReviewSummary> {
    const work = (): Promise<ReviewSummary> => this.transfer(sessionId);
    const next = (this.tails.get(sessionId) ?? Promise.resolve()).then(work, work);
    this.tails.set(sessionId, next);
    const cleanup = (): void => { if (this.tails.get(sessionId) === next) { this.tails.delete(sessionId); } };
    void next.then(cleanup, cleanup);
    return next;
  }

  private check(): void {
    if (!this.alive()) { throw new ChangeError("REVIEW_DISCONNECTED", "摘要所属连接已失效，请重新核对账本。"); }
  }

  private async transfer(sessionId: string): Promise<ReviewSummary> {
    this.check();
    const summary = await this.source(sessionId);
    this.check();
    for (const page of snapshotPages(summary, sessionId, randomUUID())) {
      this.check();
      const response = await bounded(this.send(page), this.timeoutMs);
      this.check();
      const ack = response.result;
      if (response.ok !== true || ack?.received !== true || ack.complete !== page.last || (page.last && ack.revision !== summary.revision)) {
        throw new ChangeError("REVIEW_SYNC_FAILED", "Core 未确认完整摘要，请重新同步；本地账本未受影响。");
      }
    }
    return summary;
  }
}

export function hasPendingChanges(summary: ReviewSummary): boolean {
  return summary.changes.some(c => ["pending", "conflict", "prepared", "recovery_conflict"].includes(c.status));
}

export async function bounded<T>(promise: Promise<T>, milliseconds = 10000): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([promise, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new ChangeError("REVIEW_SYNC_TIMEOUT", "等待 Core 摘要握手或确认超时。")), milliseconds);
    })]);
  } finally { if (timer) { clearTimeout(timer); } }
}
