// The delivery facts of a finished turn, mirrored from IntelliJ's DeliveryCard.
// 一轮结束后的交付事实，与 IntelliJ 的 DeliveryCard 保持同一语义。
//
// Three dimensions are read from three different owners and never borrow each other's verdict:
// execution from the terminal outcome, verification only from check records, review only from
// the ledger. Unresolved calls come from the runtime store. A completed turn can be unverified,
// and kept files can carry stale checks; collapsing them into one green tick is the bug.
// 三个维度各读自己的事实源，互不借用结论：执行看终态，验证只看检查记录，审阅只看账本，
// 未决来自运行时记录。正常结束可以是未验证的，已保留的文件也可能带着过期检查；
// 把它们压成一个绿勾正是要修的 bug。

export type DeliverySegment = { key: string; args: number[] };
export type DeliveryRow = { labelKey: string; segments: DeliverySegment[] };
export type DeliveryCard = {
  execution: DeliveryRow;
  verification: DeliveryRow;
  review: DeliveryRow;
  unresolved: DeliveryRow;
};

export const LABEL_EXECUTION = "delivery.exec";
export const LABEL_VERIFICATION = "delivery.verify";
export const LABEL_REVIEW = "delivery.review";
export const LABEL_UNRESOLVED = "delivery.unresolved";

function segment(key: string, ...args: number[]): DeliverySegment {
  return { key, args };
}

function row(labelKey: string, segments: DeliverySegment[]): DeliveryRow {
  return { labelKey, segments };
}

function text(source: unknown, name: string): string {
  if (!source || typeof source !== "object") {
    return "";
  }
  const value = (source as Record<string, unknown>)[name];
  return typeof value === "string" ? value.trim() : "";
}

function object(source: unknown, name: string): Record<string, unknown> {
  if (!source || typeof source !== "object") {
    return {};
  }
  const value = (source as Record<string, unknown>)[name];
  return value && typeof value === "object" ? (value as Record<string, unknown>) : {};
}

function list(source: Record<string, unknown>, name: string): unknown[] {
  const value = source[name];
  return Array.isArray(value) ? value : [];
}

// A finish event without an outcome or a handoff card cannot describe how the turn ended.
// 没有 outcome 也没有交接卡的结束事件，无法描述这一轮是怎么结束的。
export function deliveryPresent(finish: unknown): boolean {
  return text(finish, "outcome").length > 0 || Object.keys(object(finish, "handoff")).length > 0;
}

export function deliveryCard(finish: unknown, reviewStatuses: string[] | null): DeliveryCard {
  const handoff = object(finish, "handoff");
  const checks = checkRows(handoff);
  return {
    execution: row(LABEL_EXECUTION, execution(finish, checks)),
    verification: row(LABEL_VERIFICATION, verification(finish, handoff, checks)),
    review: row(LABEL_REVIEW, review(reviewStatuses)),
    unresolved: row(LABEL_UNRESOLVED, unresolved(finish, handoff)),
  };
}

// Each check becomes one fragment; counting happens over these fragments, so "what a status
// means" is decided in exactly one place.
// 每条检查一个片段；统计基于这些片段，「状态意味着什么」只在一个地方定义。
function checkRows(handoff: Record<string, unknown>): DeliveryRow[] {
  const rows: DeliveryRow[] = [];
  for (const item of list(handoff, "checks")) {
    if (!item || typeof item !== "object") {
      continue;
    }
    const check = item as Record<string, unknown>;
    const status = text(check, "status");
    let key = "delivery.verify.unknown";
    if (status === "passed") {
      key = "delivery.verify.passed";
    } else if (status === "failed") {
      key = "delivery.verify.failed";
    } else if (status === "stale") {
      key = "delivery.verify.stale";
    }
    // Evidence whose inputs changed during the run is not a pass.
    // 检查期间输入发生变化的证据不算通过。
    if (status === "passed" && text(check, "invalidation").length > 0) {
      key = "delivery.verify.stale";
    }
    rows.push(row(LABEL_VERIFICATION, [segment(key)]));
  }
  return rows;
}

function execution(finish: unknown, checks: DeliveryRow[]): DeliverySegment[] {
  const segments: DeliverySegment[] = [];
  const outcome = text(finish, "outcome");
  const known = ["completed", "partial", "failed", "cancelled", "interrupted"];
  if (known.includes(outcome)) {
    segments.push(segment(`delivery.exec.${outcome}`));
  } else {
    segments.push(segment(outcome ? "delivery.exec.unknown" : "delivery.exec.missing"));
  }
  // A failed required check keeps the turn from reading as a clean completion, even when the
  // loop itself stopped normally.
  // 必需检查失败时，即使循环正常收尾，也不能读成干净完成。
  if (checks.some(check => check.segments.some(item => item.key === "delivery.verify.failed"))) {
    segments.push(segment("delivery.exec.checksFailed"));
  }
  return segments;
}

function verification(
  finish: unknown,
  handoff: Record<string, unknown>,
  checks: DeliveryRow[],
): DeliverySegment[] {
  if (checks.length === 0) {
    const skipped = list(handoff, "skippedChecks").length;
    return [skipped > 0 ? segment("delivery.verify.notRun", skipped) : segment("delivery.verify.none")];
  }
  const segments: DeliverySegment[] = [];
  // Stale evidence is stated first: it once passed and no longer holds.
  // 过期证据最先说清楚：曾经通过，现在不再有效。
  if (text(finish, "verification") === "stale") {
    segments.push(segment("delivery.verify.stale"));
  }
  const counts = { passed: 0, failed: 0, stale: 0, unknown: 0 };
  for (const check of checks) {
    for (const item of check.segments) {
      if (item.key === "delivery.verify.passed") {
        counts.passed += 1;
      } else if (item.key === "delivery.verify.failed") {
        counts.failed += 1;
      } else if (item.key === "delivery.verify.stale") {
        counts.stale += 1;
      } else {
        counts.unknown += 1;
      }
    }
  }
  if (counts.passed > 0) {
    segments.push(segment("delivery.verify.passed", counts.passed));
  }
  if (counts.failed > 0) {
    segments.push(segment("delivery.verify.failed", counts.failed));
  }
  if (counts.stale > 0) {
    segments.push(segment("delivery.verify.staleCount", counts.stale));
  }
  if (counts.unknown > 0) {
    segments.push(segment("delivery.verify.unknown", counts.unknown));
  }
  return segments;
}

// The ledger is the only source: pending rows that happen to be visible are not the whole story,
// and conflicts stay visible even when nothing is pending.
// 只认账本：当前可见的待处理行不代表全部，冲突即使没有待处理项也要显形。
function review(statuses: string[] | null): DeliverySegment[] {
  if (statuses === null) {
    return [segment("delivery.review.unknown")];
  }
  const counts = { pending: 0, conflict: 0, kept: 0, undone: 0 };
  for (const status of statuses) {
    if (status === "pending" || status === "prepared") {
      counts.pending += 1;
    } else if (status === "conflict" || status === "recovery_conflict") {
      counts.conflict += 1;
    } else if (status === "kept") {
      counts.kept += 1;
    } else if (status === "undone" || status === "net_zero") {
      counts.undone += 1;
    }
  }
  const segments: DeliverySegment[] = [];
  if (counts.pending > 0) {
    segments.push(segment("delivery.review.pending", counts.pending));
  }
  if (counts.conflict > 0) {
    segments.push(segment("delivery.review.conflict", counts.conflict));
  }
  if (counts.kept > 0) {
    segments.push(segment("delivery.review.kept", counts.kept));
  }
  if (counts.undone > 0) {
    segments.push(segment("delivery.review.undone", counts.undone));
  }
  return segments.length > 0 ? segments : [segment("delivery.review.none")];
}

function unresolved(finish: unknown, handoff: Record<string, unknown>): DeliverySegment[] {
  const root = finish && typeof finish === "object" ? (finish as Record<string, unknown>) : {};
  let count = list(root, "unresolved").length;
  if (count === 0) {
    count = list(handoff, "unresolved").length;
  }
  if (count === 0) {
    return [segment("delivery.unresolved.none")];
  }
  return [segment("delivery.unresolved.count", count), segment("delivery.unresolved.hint")];
}

// One row as one sentence, joined with the separator the current UI language supplies.
// 一行拼成一句话，分隔符跟随当前界面语言。
export function rowText(
  row: DeliveryRow,
  translate: (key: string, ...args: Array<string | number>) => string,
): string {
  const separator = translate("delivery.separator");
  return row.segments.map(item => translate(item.key, ...item.args)).join(separator);
}

// Failed checks and unresolved calls are the evidence behind the card; naming them keeps the
// next step from requiring a log hunt.
// 失败的检查与未决调用是卡片的证据；直接点名，下一步不需要翻日志。
export function deliveryEvidence(finish: unknown): string {
  const parts: string[] = [];
  const handoff = object(finish, "handoff");
  for (const item of list(handoff, "checks")) {
    if (!item || typeof item !== "object") {
      continue;
    }
    const check = item as Record<string, unknown>;
    if (text(check, "status") !== "failed") {
      continue;
    }
    const label = text(check, "label") || text(check, "profileId") || text(check, "verificationId");
    const exit = check.exitCode === null || check.exitCode === undefined ? "" : String(check.exitCode);
    parts.push(exit ? `${label} (${exit})` : label);
  }
  if (finish && typeof finish === "object") {
    for (const item of list(finish as Record<string, unknown>, "unresolved")) {
      if (item !== null && item !== undefined) {
        parts.push(String(item));
      }
    }
  }
  return parts.join(" · ");
}
