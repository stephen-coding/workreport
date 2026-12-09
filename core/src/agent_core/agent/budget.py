"""Root-level usage budgets with atomic reservations.

Every provider attempt is accounted exactly once — main agent, subagents, team
members and retries alike.  The request id is assigned at the transport boundary
*before* dispatch, so the parent never adds a child's totals a second time.

Reservation rules (3.7 design, §6.4):

* estimated input tokens plus the requested output ceiling are reserved before
  dispatch;
* reported usage settles the reservation once;
* a definitely undispatched request releases it;
* uncertain delivery with missing usage stays **estimated**, never free;
* a retry is a separate attempt with its own reservation.

This is a scheduling guard over observed/estimated usage, not a prediction of an
external provider's invoice.

Python 3.9 compatible.
"""

import logging
import threading
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

from agent_core.protocol import ErrorCode, RpcError

LOGGER = logging.getLogger(__name__)

DEFAULT_ROOT_BUDGET = 100000
WARN_RATIO = 0.8
RESERVED = "reserved"
SETTLED = "settled"
RELEASED = "released"


class BudgetExhausted(RpcError):
    def __init__(self, message: str) -> None:
        super().__init__(ErrorCode.USAGE_EXHAUSTED, message)


@dataclass
class Reservation:
    request_id: str
    agent_id: str = "main"
    estimated_in: int = 0
    requested_out: int = 0
    state: str = RESERVED
    reported_in: int = 0
    reported_out: int = 0
    created_at: float = field(default_factory=time.time)

    def payload(self) -> Dict[str, Any]:
        return {
            "requestId": self.request_id,
            "agentId": self.agent_id,
            "reservedIn": self.estimated_in,
            "reservedOut": self.requested_out,
            "state": self.state,
        }


class RootBudget:
    """Reservations and aggregate usage for one root task."""

    def __init__(self, task_id: str, limit: int = DEFAULT_ROOT_BUDGET,
                 store: Optional[Any] = None) -> None:
        self.task_id = task_id or ""
        self.limit = max(0, int(limit or 0))
        self.store = store
        self._reservations: Dict[str, Reservation] = {}
        self._lock = threading.Lock()

    # ------------------------------------------------------------- accounting

    def reserve(self, estimated_in: int, requested_out: int,
                agent_id: str = "main") -> Reservation:
        """Reserve before dispatch; raises when the root budget cannot hold it."""
        need = max(0, int(estimated_in)) + max(0, int(requested_out))
        with self._lock:
            # Must not call used_tokens() here: it takes the same non-reentrant
            # lock and the reservation would deadlock every provider call.
            # 这里不能调 used_tokens()：它会再次获取同一把不可重入锁，导致每次请求死锁。
            used = self._used_unlocked()
            if self.limit and used + need > self.limit:
                raise BudgetExhausted(
                    "根任务 token 预算已用尽（%d/%d）；已应用的编辑会保留，"
                    "可以核对结果后作为新任务继续。" % (used, self.limit))
            reservation = Reservation(request_id=uuid.uuid4().hex[:12], agent_id=agent_id,
                                      estimated_in=max(0, int(estimated_in)),
                                      requested_out=max(0, int(requested_out)))
            self._reservations[reservation.request_id] = reservation
        if self.store is not None:
            try:
                self.store.reserve_request(reservation.request_id, self.task_id,
                                           reservation.estimated_in,
                                           reservation.requested_out, agent_id)
            except Exception:  # pragma: no cover - store already reports its own errors
                LOGGER.debug("runtime store reservation failed", exc_info=True)
        return reservation

    def settle(self, request_id: str, reported_in: int, reported_out: int) -> None:
        """Settle once; duplicate result frames never add usage twice."""
        with self._lock:
            reservation = self._reservations.get(request_id)
            if reservation is None or reservation.state != RESERVED:
                return
            reservation.state = SETTLED
            reservation.reported_in = max(0, int(reported_in))
            reservation.reported_out = max(0, int(reported_out))
        if self.store is not None:
            try:
                self.store.settle_request(request_id, reported_in, reported_out)
            except Exception:  # pragma: no cover
                LOGGER.debug("runtime store settle failed", exc_info=True)

    def release(self, request_id: str) -> None:
        """A request that definitely never left the process frees its hold."""
        with self._lock:
            reservation = self._reservations.get(request_id)
            if reservation is None or reservation.state != RESERVED:
                return
            reservation.state = RELEASED
        if self.store is not None:
            try:
                self.store.release_request(request_id)
            except Exception:  # pragma: no cover
                LOGGER.debug("runtime store release failed", exc_info=True)

    # ---------------------------------------------------------------- totals

    def _used_unlocked(self) -> int:
        """Reported usage plus reservations that are still uncertain."""
        total = 0
        for reservation in self._reservations.values():
            if reservation.state == SETTLED:
                total += reservation.reported_in + reservation.reported_out
            elif reservation.state == RESERVED:
                total += reservation.estimated_in + reservation.requested_out
        return total

    def used_tokens(self) -> int:
        """Reported usage plus reservations that are still uncertain."""
        with self._lock:
            return self._used_unlocked()

    def remaining(self) -> int:
        return max(0, self.limit - self.used_tokens()) if self.limit else 0

    def exhausted(self, estimated_in: int = 0, requested_out: int = 0) -> bool:
        if not self.limit:
            return False
        return self.used_tokens() + int(estimated_in) + int(requested_out) > self.limit

    def warn(self) -> bool:
        if not self.limit:
            return False
        return self.used_tokens() >= int(self.limit * WARN_RATIO)

    def payload(self) -> Dict[str, Any]:
        used = self.used_tokens()
        estimated = any(item.state == RESERVED for item in self._reservations.values())
        return {
            "taskId": self.task_id,
            "limit": self.limit,
            "used": used,
            "remaining": self.remaining(),
            "ratio": round(used / self.limit, 4) if self.limit else 0.0,
            "warning": self.warn(),
            "estimated": estimated,
            "reservations": [item.payload() for item in self._reservations.values()
                             if item.state == RESERVED][:20],
        }


class BudgetRegistry:
    """One ``RootBudget`` per root task; children never bill their own root."""
    def __init__(self, limit: int = DEFAULT_ROOT_BUDGET,
                 store_factory=None) -> None:
        self.default_limit = max(0, int(limit or 0))
        self._budgets: Dict[str, RootBudget] = {}
        self._store_factory = store_factory

    def budget_for(self, task_id: str, limit: Optional[int] = None) -> RootBudget:
        existing = self._budgets.get(task_id)
        if existing is not None:
            return existing
        store = None
        if self._store_factory is not None:
            try:
                store = self._store_factory()
            except Exception:  # pragma: no cover - budget must survive a broken store
                store = None
        budget = RootBudget(task_id, self.default_limit if limit is None else limit, store)
        self._budgets[task_id] = budget
        return budget

    def forget(self, task_id: str) -> None:
        self._budgets.pop(task_id, None)

    def snapshot(self, task_id: str) -> Optional[Dict[str, Any]]:
        budget = self._budgets.get(task_id)
        return budget.payload() if budget is not None else None


class _AttemptLedger:
    """One reservation per real transport dispatch inside a single call.

    The provider reports every dispatch through this object, so a retry or a
    tool-definition fallback is billed separately instead of hiding inside one
    reservation taken before the whole ``chat_stream``.
    每次真正发出的 HTTP 请求各占一条预留；重试与回退不再共用一个额度。
    """

    def __init__(self, budget: RootBudget, agent_id: str, estimated_in: int,
                 requested_out: int) -> None:
        self._budget = budget
        self._agent_id = agent_id
        self._estimated_in = estimated_in
        self._requested_out = requested_out
        self._ids: List[str] = []
        self._dispatched = 0

    def dispatch(self) -> None:
        """Called right before a request leaves the process."""
        self._dispatched += 1
        self._ids.append(self._budget.reserve(
            self._estimated_in, self._requested_out, self._agent_id).request_id)

    def abandon(self) -> None:
        """That attempt provably never billed: free the hold it took."""
        if self._ids:
            self._budget.release(self._ids.pop())

    def settle(self, reported_in: int, reported_out: int) -> None:
        """The delivered attempt carries the reported usage."""
        if self._ids:
            self._budget.settle(self._ids[-1], reported_in, reported_out)

    def ensure_dispatch(self) -> None:
        """A provider that reports nothing is billed as one dispatch."""
        if not self._dispatched:
            self.dispatch()


class BudgetedProvider:
    """Provider proxy that reserves per dispatch and settles once.

    The reservation is created at the transport boundary, so it covers the main
    agent, subagents, team members and retries without the parent adding child
    totals a second time.  Providers that support it report each dispatch
    through ``_budget_ledger``; the rest fall back to a single reservation.
    """

    def __init__(self, provider: Any, budget: RootBudget, task_id: str = "",
                 agent_id: str = "main") -> None:
        self._provider = provider
        self._budget = budget
        self._task_id = task_id
        self._agent_id = agent_id

    def __getattr__(self, item: str) -> Any:
        return getattr(self._provider, item)

    async def chat_stream(self, messages, tools, config, on_token, on_tool_call,
                          on_reasoning=None):
        # Imported lazily: llm.context imports protocol, not this module.
        from agent_core.llm.context import estimate_tokens, tool_schema_tokens

        estimated_in = sum(estimate_tokens(message.content or "") for message in messages)
        estimated_in += tool_schema_tokens(tools)
        try:
            requested_out = max(1, int(getattr(config, "max_tokens", 0) or 0))
        except (TypeError, ValueError):
            requested_out = 1
        ledger = _AttemptLedger(self._budget, self._agent_id, estimated_in, requested_out)
        provider = self._provider
        previous = getattr(provider, "_budget_ledger", None)
        setattr(provider, "_budget_ledger", ledger)
        try:
            result = await provider.chat_stream(
                messages, tools=tools, config=config, on_token=on_token,
                on_tool_call=on_tool_call, on_reasoning=on_reasoning)
        except BaseException:
            # A provider that reports nothing still sent one request.
            ledger.ensure_dispatch()
            raise
        finally:
            setattr(provider, "_budget_ledger", previous)
        ledger.ensure_dispatch()
        usage = getattr(result, "usage", None) or {}
        reported_in = int(usage.get("in") or 0)
        reported_out = int(usage.get("out") or 0)
        if reported_in or reported_out or int(usage.get("total") or 0):
            ledger.settle(reported_in,
                          reported_out or int(usage.get("total") or 0) - reported_in)
        # No usage in the response: the reservation stays held and is reported as
        # estimated, because an attempt that never named its cost is not free.
        # 端点不报用量时保留预留：一次没报成本的调用不等于免费。
        return result


__all__ = [
    "BudgetExhausted", "BudgetRegistry", "BudgetedProvider", "DEFAULT_ROOT_BUDGET",
    "RELEASED", "RESERVED", "Reservation", "RootBudget", "SETTLED", "WARN_RATIO",
]
