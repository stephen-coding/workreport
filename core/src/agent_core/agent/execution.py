"""任务身份与活跃时间预算；等待用户/写队列不消耗父代理执行预算。"""

import asyncio
import contextvars
import time
import uuid
from contextlib import contextmanager
from dataclasses import dataclass
from typing import Any, Dict, Optional, Tuple

from agent_core.protocol import ChatConfig


@dataclass(frozen=True)
class ExecutionContext:
    session_id: str = ""
    task_id: str = ""
    agent_id: str = ""
    config: Optional[ChatConfig] = None
    user_input: str = ""
    review_summary: Optional[Dict[str, Any]] = None


current_execution = contextvars.ContextVar("execution_context", default=ExecutionContext())
WAITING = frozenset(("queued", "awaiting_approval"))


class ActiveBudget:
    def __init__(self, seconds: float) -> None:
        self.remaining = seconds
        self.updated = time.monotonic()
        self.activities: Dict[str, str] = {}

    def refresh(self) -> None:
        now = time.monotonic()
        paused = bool(self.activities) and all(stage in WAITING for stage in self.activities.values())
        if not paused:
            self.remaining -= now - self.updated
        self.updated = now


_budgets: contextvars.ContextVar[Tuple[ActiveBudget, ...]] = contextvars.ContextVar(
    "active_budgets", default=())


class Activity:
    def __init__(self, stage: str = "running") -> None:
        self.id = uuid.uuid4().hex
        self.budgets = _budgets.get()
        self.closed = False
        self.stage = stage
        self.set(stage)

    def set(self, stage: str) -> None:
        if self.closed:
            return
        for budget in self.budgets:
            budget.refresh()
            budget.activities[self.id] = stage
        self.stage = stage

    def close(self) -> None:
        if self.closed:
            return
        for budget in self.budgets:
            budget.refresh()
            budget.activities.pop(self.id, None)
        self.closed = True


_current_activity = contextvars.ContextVar("current_activity", default=None)


@contextmanager
def activity(stage: str = "running"):
    item = Activity(stage)
    token = _current_activity.set(item)
    try:
        yield item
    finally:
        _current_activity.reset(token)
        item.close()


@contextmanager
def waiting(stage: str = "awaiting_approval"):
    """暂停当前叶子操作，避免确认卡外层的 running 抵消等待状态。"""
    item = _current_activity.get()
    if item is None:
        with activity(stage):
            yield
    else:
        previous = item.stage
        item.set(stage)
        try:
            yield
        finally:
            item.set(previous)


async def wait_active(awaitable, timeout: float):
    """取消时等待子协程收尾，避免父任务结束后子调用继续执行。"""
    budget = ActiveBudget(timeout)
    token = _budgets.set(_budgets.get() + (budget,))
    try:
        task = asyncio.ensure_future(awaitable)
    finally:
        _budgets.reset(token)
    try:
        while not task.done():
            budget.refresh()
            if budget.remaining <= 0:
                raise asyncio.TimeoutError()
            await asyncio.wait({task}, timeout=min(0.1, max(0.001, budget.remaining)))
        return task.result()
    finally:
        if not task.done():
            task.cancel()
        await asyncio.gather(task, return_exceptions=True)
