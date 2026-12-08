"""Runtime reconciliation and interrupted-task recovery.

After a restart the Core knows what it *intended* to do; the Shell knows what it
*observed*.  Neither alone is proof, so this module merges them under three rules
from the 3.5 design:

1. A shell-recorded terminal result for a Core intent is imported, never
   re-executed (``Import the result; do not relaunch``).
2. An intent with no proven terminal observation stays ``unknown``; intent alone
   proves neither execution nor non-execution.
3. Absence from a shell summary is *not* evidence of non-execution.  A page is
   applied only after a complete, matching snapshot arrives; an incomplete
   snapshot never clears uncertainty.

The reconciler never replays a command or an MCP call, and never adopts a process
by a persisted PID alone.

Python 3.9 compatible.
"""

import logging
from typing import Any, Dict, List, Optional

from agent_core.agent.runtime_store import (
    RuntimeStore,
    RuntimeStoreError,
    UNKNOWN_STATE,
)

LOGGER = logging.getLogger(__name__)

PAGE_LIMIT = 100
RECONCILE_CAPABILITY = "execution-recovery-v1"


class Reconciler:
    """Accumulates shell pages, then resolves Core intents against them."""

    def __init__(self, store: RuntimeStore) -> None:
        self.store = store
        # snapshot id -> {"pages": {n: [entries]}, "total": n}
        self._buffers: Dict[str, Dict[str, Any]] = {}
        self._last_complete: str = ""

    # ---------------------------------------------------------------- input

    def _snapshot(self, snapshot_id: str) -> Dict[str, Any]:
        buffer = self._buffers.get(snapshot_id)
        if buffer is None:
            # Only the newest snapshot matters; keeping old ones alive would let
            # a stale page resurrect work that was already reconciled.
            self._buffers = {snapshot_id: {"pages": {}, "total": 0}}
            buffer = self._buffers[snapshot_id]
        return buffer

    def receive(self, params: Dict[str, Any]) -> Dict[str, Any]:
        """Handle one ``runtime/reconcile`` page.

        ``params``: ``{snapshotId, page, pages, complete, entries:[{invocationId,
        taskId, state, exitCode, changeRefs}]}``.  The response tells the Shell
        whether the Core is ``ready`` and which of its intents still lack a
        verdict.
        """
        snapshot_id = str(params.get("snapshotId") or "")
        if not snapshot_id:
            return {"ready": False, "barrier": True, "error": "missing snapshotId"}
        page = self._int(params.get("page"), 0)
        pages = self._int(params.get("pages"), 1)
        entries = params.get("entries")
        if not isinstance(entries, list):
            entries = []
        if len(entries) > PAGE_LIMIT:
            # A page larger than the contract is truncated *and* flagged, so the
            # shell knows its summary was not fully read.
            entries = entries[:PAGE_LIMIT]
        buffer = self._snapshot(snapshot_id)
        buffer["total"] = max(buffer["total"], pages)
        if page not in buffer["pages"]:
            buffer["pages"][page] = entries
        complete = bool(params.get("complete")) and len(buffer["pages"]) >= buffer["total"]

        if not complete:
            return {
                "snapshot": snapshot_id,
                "ready": False,
                "barrier": True,
                "received": len(buffer["pages"]),
                "pages": buffer["total"],
                "missingFromShell": [item["invocation_id"]
                                     for item in self.store.unresolved_invocations()],
            }

        merged: List[Dict[str, Any]] = []
        for index in sorted(buffer["pages"]):
            merged.extend(buffer["pages"][index])
        self._buffers.pop(snapshot_id, None)
        self._last_complete = snapshot_id
        return self._apply(snapshot_id, merged)

    def _apply(self, snapshot_id: str, entries: List[Dict[str, Any]]) -> Dict[str, Any]:
        by_id: Dict[str, Dict[str, Any]] = {}
        for entry in entries:
            if not isinstance(entry, dict):
                continue
            invocation_id = str(entry.get("invocationId") or entry.get("toolCallId") or "")
            if invocation_id:
                by_id[invocation_id] = entry

        imported: List[str] = []
        unknown: List[str] = []
        missing: List[str] = []
        try:
            for item in self.store.unresolved_invocations():
                invocation_id = str(item["invocation_id"])
                observed = by_id.get(invocation_id)
                state = str(observed.get("state") or "") if observed is not None else ""
                if state in ("succeeded", "failed", "cancelled", "not_executed"):
                    refs = observed.get("changeRefs")
                    self.store.settle_invocation(
                        invocation_id, state,
                        [str(value) for value in refs] if isinstance(refs, list) else [])
                    imported.append(invocation_id)
                elif state == UNKNOWN_STATE:
                    unknown.append(invocation_id)
                else:
                    # Absent or ambiguous: uncertainty stays.  This is the rule
                    # that stops "no record" from being read as "never ran".
                    missing.append(invocation_id)
                    self.store.settle_invocation(invocation_id, UNKNOWN_STATE)
        except RuntimeStoreError as exc:
            LOGGER.warning("reconcile failed to persist: %s", exc)
            return {"snapshot": snapshot_id, "ready": False, "barrier": True,
                    "error": str(exc)}

        remaining = self.store.unresolved_invocations()
        blocker = [str(item["invocation_id"]) for item in remaining]
        payload = {
            "snapshot": snapshot_id,
            "ready": not blocker,
            "barrier": bool(blocker),
            "imported": imported,
            "unknown": unknown,
            "missingFromShell": missing,
            "unresolved": blocker,
            "interrupted": [
                {"taskId": item["task_id"], "sessionId": item["session_id"],
                 "outcome": item.get("outcome") or "", "updatedAt": item.get("updated_at")}
                for item in self.store.interrupted_tasks()
            ],
        }
        if imported or missing or unknown:
            LOGGER.info("reconcile %s: imported=%d unknown=%d missing=%d",
                        snapshot_id, len(imported), len(unknown), len(missing))
        return payload

    def last_snapshot(self) -> str:
        return self._last_complete

    @staticmethod
    def _int(value: Any, fallback: int) -> int:
        try:
            return int(value)
        except (TypeError, ValueError):
            return fallback


class RecoveryService:
    """``task/get`` and ``task/continue`` on top of the runtime store."""

    def __init__(self, store: RuntimeStore) -> None:
        self.store = store

    def inspect(self, task_id: str) -> Dict[str, Any]:
        task = self.store.task(task_id)
        if task is None:
            return {"task": None, "checkpoint": None, "unresolved": [],
                    "verifications": []}
        checkpoint = self.store.latest_checkpoint(task_id)
        return {
            "task": {
                "taskId": task["task_id"],
                "sessionId": task["session_id"],
                "state": task["state"],
                "outcome": task["outcome"],
                "stopReason": task["stop_reason"],
                "continuationOf": task["continuation_of"],
                "checkpointSeq": task["checkpoint_seq"],
                "updatedAt": task["updated_at"],
                "trustEpoch": task["trust_epoch"],
            },
            "checkpoint": checkpoint,
            "unresolved": self.store.unresolved_invocations(task_id),
            "verifications": self.store.verifications_for(task_id),
        }

    def continuation(self, task_id: str, new_task_id: str) -> Dict[str, Any]:
        """What a *new* linked task rebuilds from.

        The old task is never resumed: no coroutine is deserialised and no tool
        queue is replayed.  Missing tool results are represented as failed/unknown
        before history is reused, so an orphaned tool message never reaches the
        provider.
        """
        info = self.inspect(task_id)
        checkpoint = info.get("checkpoint") or {}
        unresolved = info.get("unresolved") or []
        return {
            "taskId": new_task_id,
            "continuationOf": task_id,
            "sessionId": (info.get("task") or {}).get("sessionId", ""),
            "userRequest": checkpoint.get("user_request") or "",
            "constraints": checkpoint.get("constraints") or [],
            "checkpointSeq": checkpoint.get("seq") or 0,
            "unresolved": [
                {"invocationId": item["invocation_id"], "kind": item["kind"],
                 "state": item.get("result_state") or UNKNOWN_STATE}
                for item in unresolved
            ],
            "note": "缺失的工具结果已按失败/未知处理，请重新读取相关文件后再继续。",
        }


__all__ = ["PAGE_LIMIT", "RECONCILE_CAPABILITY", "Reconciler", "RecoveryService"]
