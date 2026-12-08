"""Explicit terminal outcomes for one agent task.

A provider ``finish_reason`` only says why a single stream stopped.  It cannot
tell a user whether the task reached a usable answer, ran out of budget, or was
interrupted with effects still unresolved.  This module keeps that distinction
separate from the transport layer:

* ``completed``   — a normal terminal answer with no known unfinished mandatory step.
                    This is *not* proof of correctness.
* ``partial``     — useful work exists, but a limit, refusal, failed required
                    check or remaining task prevented completion.
* ``failed``      — execution failed without a usable completion.
* ``cancelled``   — cancellation settled with no unresolved effectful attempt.
* ``interrupted`` — process loss or unsettled effects prevent a definitive account.

Python 3.9 compatible.
"""

from dataclasses import dataclass, field
from typing import Any, Dict, Optional


class Outcome:
    COMPLETED = "completed"
    PARTIAL = "partial"
    FAILED = "failed"
    CANCELLED = "cancelled"
    INTERRUPTED = "interrupted"


class StopReason:
    NORMAL = "normal"
    ITERATION_LIMIT = "iteration_limit"
    CONTEXT_EXHAUSTED = "context_exhausted"
    BUDGET_EXHAUSTED = "budget_exhausted"
    PERMISSION_DENIED = "permission_denied"
    UNKNOWN_TOOL_LIMIT = "unknown_tool_limit"
    PROVIDER_ERROR = "provider_error"
    VERIFICATION_FAILED = "verification_failed"
    USER_CANCELLED = "user_cancelled"
    PROCESS_LOST = "process_lost"


# A stop reason that still produced a useful answer is "partial", never
# "completed": a truncated stream must not read like a finished job.
_PARTIAL_REASONS = frozenset((
    StopReason.ITERATION_LIMIT,
    StopReason.CONTEXT_EXHAUSTED,
    StopReason.BUDGET_EXHAUSTED,
    StopReason.PERMISSION_DENIED,
    StopReason.UNKNOWN_TOOL_LIMIT,
    StopReason.VERIFICATION_FAILED,
))

_FAILED_REASONS = frozenset((
    StopReason.PROVIDER_ERROR,
    StopReason.PROCESS_LOST,
))


def outcome_for(stop_reason: str, produced_answer: bool = True) -> str:
    """Map a stop reason to a runtime outcome.

    ``produced_answer`` is False when the loop ended without any assistant text
    (e.g. the first provider call raised); that is a failure, not a partial.
    """
    reason = stop_reason or StopReason.NORMAL
    if reason == StopReason.USER_CANCELLED:
        return Outcome.CANCELLED
    if reason == StopReason.PROCESS_LOST:
        return Outcome.INTERRUPTED
    if reason in _FAILED_REASONS:
        return Outcome.FAILED
    if reason in _PARTIAL_REASONS:
        return Outcome.PARTIAL
    return Outcome.COMPLETED if produced_answer else Outcome.FAILED


@dataclass
class TerminalState:
    """The one object a Shell should read to describe how a task ended."""

    outcome: str = Outcome.FAILED
    stop_reason: str = StopReason.NORMAL
    detail: str = ""
    # 3.7 dimensions stay separate on purpose: a stopped stream is not a passing
    # verification, passing checks do not Keep edits, and kept edits do not imply
    # passing checks.  Each is filled by its own owner.
    verification: str = "unverified"
    review: str = "none"
    # Invocations that could not be settled; empty means "nothing uncertain".
    unresolved: list = field(default_factory=list)
    # Verification records created for this task (ids only; bodies live in the store).
    verifications: list = field(default_factory=list)
    usage: Dict[str, Any] = field(default_factory=dict)
    usage_estimated: bool = False
    # Compact handoff card (3.7 §6.5): changed files and review state, checks that
    # actually ran, checks that were skipped and why, unresolved attempts, usage.
    # 交接卡片：改了什么、跑过哪些检查、哪些没跑及原因、未决调用、用量。
    handoff: Dict[str, Any] = field(default_factory=dict)

    def payload(self) -> Dict[str, Any]:
        data: Dict[str, Any] = {
            "outcome": self.outcome,
            "stopReason": self.stop_reason,
            "verification": self.verification,
            "review": self.review,
        }
        if self.detail:
            data["detail"] = self.detail
        if self.unresolved:
            data["unresolved"] = list(self.unresolved)
        if self.verifications:
            data["verifications"] = list(self.verifications)
        if self.usage:
            data["usage"] = dict(self.usage)
            data["usageEstimated"] = bool(self.usage_estimated)
        if self.handoff:
            data["handoff"] = dict(self.handoff)
        return data

    @classmethod
    def completed(cls, usage: Optional[Dict[str, Any]] = None) -> "TerminalState":
        return cls(outcome=Outcome.COMPLETED, stop_reason=StopReason.NORMAL,
                   usage=usage or {})

    def settled(self) -> bool:
        """True when nothing effectful is left in an unknown state."""
        return self.outcome in (Outcome.COMPLETED, Outcome.PARTIAL,
                                Outcome.FAILED, Outcome.CANCELLED)
