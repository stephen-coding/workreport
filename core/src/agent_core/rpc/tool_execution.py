"""远程工具的唯一关联、分阶段期限与取消收尾，不操作用户文件。"""

import asyncio
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Dict

from agent_core.agent.execution import Activity, current_execution
from agent_core.protocol import ToolCall, ToolDef, ToolEffect, ToolResult

LIFECYCLE_CAPABILITY = "tool-lifecycle-v2"
TERMINAL_STATES = frozenset(("succeeded", "failed", "cancelled", "not_executed"))


class RemoteCancelled(asyncio.CancelledError):
    def __init__(self, result: ToolResult) -> None:
        super().__init__()
        self.tool_result = result


@dataclass
class PendingInvocation:
    call: ToolCall
    task_id: str
    session_id: str
    future: asyncio.Future
    lifecycle: bool
    execution_timeout: float
    activity: Activity
    stage: str = "accepted"
    updated: float = field(default_factory=time.monotonic)
    last_signal: float = field(default_factory=time.monotonic)
    spent: Dict[str, float] = field(default_factory=dict)
    approval_seen: bool = False
    uncertain: bool = False

    def account(self) -> None:
        now = time.monotonic()
        self.spent[self.stage] = self.spent.get(self.stage, 0.0) + now - self.updated
        self.updated = now


class RemoteExecutions:
    def __init__(self, send: Callable, capabilities: Callable,
                 accept_timeout: float = 10.0, queue_timeout: float = 900.0,
                 approval_timeout: float = 1800.0, heartbeat_timeout: float = 20.0,
                 settle_timeout: float = 2.0) -> None:
        self.send = send
        self.capabilities = capabilities
        self.accept_timeout = accept_timeout
        self.queue_timeout = queue_timeout
        self.approval_timeout = approval_timeout
        self.heartbeat_timeout = heartbeat_timeout
        self.settle_timeout = settle_timeout
        self.pending: Dict[str, PendingInvocation] = {}
        self.cancelled_tasks = set()

    @staticmethod
    def execution_timeout(call: ToolCall, definition: ToolDef) -> float:
        if call.name != "run_command":
            return definition.timeout_sec
        try:
            seconds = float(call.arguments.get("timeout_sec", 120))
        except (TypeError, ValueError):
            seconds = 120.0
        if not 1 <= seconds <= 600:
            seconds = max(1.0, min(600.0, seconds)) if seconds == seconds else 120.0
        return seconds

    def unresolved(self, session_id: str) -> bool:
        return any(item.session_id == session_id and item.uncertain
                   for item in self.pending.values())

    async def invoke(self, call: ToolCall, definition: ToolDef,
                     payload: Dict[str, Any]) -> ToolResult:
        key = call.invocation_id
        context = current_execution.get()
        task_id = payload.get("taskId", "")
        if task_id and task_id in self.cancelled_tasks:
            return ToolResult(tool_call_id=call.id, ok=False, state="not_executed",
                              error="任务已取消，工具未执行。", error_code="CANCELLED")
        if definition.effect == ToolEffect.SIDE_EFFECT and any(
                item.uncertain for item in self.pending.values()):
            return ToolResult(tool_call_id=call.id, ok=False, state="not_executed",
                              error="存在状态待核对的操作，禁止继续执行副作用工具。",
                              error_code="TOOL_RESULT_UNKNOWN")
        if key in self.pending:
            return ToolResult(tool_call_id=call.id, ok=False,
                              error="调用实例已存在，禁止重复执行。", error_code="DUPLICATE_INVOCATION")
        lifecycle = LIFECYCLE_CAPABILITY in self.capabilities()
        execution_timeout = self.execution_timeout(call, definition)
        item = PendingInvocation(call=call, task_id=payload.get("taskId", ""),
                                 session_id=context.session_id,
                                 future=asyncio.get_running_loop().create_future(),
                                 lifecycle=lifecycle, execution_timeout=execution_timeout,
                                 activity=Activity("running"))
        self.pending[key] = item
        payload = dict(payload)
        payload.update({
            "invocationId": key,
            "toolCallId": call.id if lifecycle else key,
            "sessionId": context.session_id,
            "agentId": context.agent_id or "main",
            "executionTimeoutSec": execution_timeout,
            "editReviewMode": context.config.edit_review_mode if context.config else "before_apply",
        })
        try:
            self.send("tool/invoke", payload)
            if lifecycle:
                return await self._wait(item)
            # 旧 Shell 没有阶段反馈，兼容预览等待，但不宣称可安全取消。
            legacy_timeout = (self.approval_timeout + execution_timeout
                              if payload.get("permission") != "auto" else execution_timeout + 10)
            return await asyncio.wait_for(asyncio.shield(item.future), legacy_timeout)
        except asyncio.TimeoutError:
            result = await self._settle(item, "timeout")
            if result is not None:
                return result
            item.uncertain = True
            return ToolResult(tool_call_id=call.id, ok=False, invocation_id=key,
                              state="unknown", error_code="TOOL_RESULT_UNKNOWN",
                              error="工具响应超时，已请求停止；文件状态待核对，禁止自动重复写入。")
        except asyncio.CancelledError:
            item.uncertain = True
            result = await self._settle(item, "cancelled")
            item.uncertain = result is None or result.state == "unknown"
            raise RemoteCancelled(result or ToolResult(
                tool_call_id=call.id, ok=False, invocation_id=key, state="unknown",
                error_code="TOOL_RESULT_UNKNOWN", error="已请求停止，工具最终状态待核对。"))
        except Exception:
            item.uncertain = True
            raise
        finally:
            item.activity.close()
            if item.future.done() and not item.uncertain:
                self.pending.pop(key, None)

    async def _wait(self, item: PendingInvocation) -> ToolResult:
        limits = {"accepted": self.accept_timeout, "queued": self.queue_timeout,
                  "awaiting_approval": self.approval_timeout, "running": item.execution_timeout}
        while not item.future.done():
            item.account()
            if item.spent.get(item.stage, 0) >= limits[item.stage]:
                raise asyncio.TimeoutError()
            if time.monotonic() - item.last_signal > self.heartbeat_timeout:
                raise asyncio.TimeoutError()
            remaining = limits[item.stage] - item.spent.get(item.stage, 0)
            heartbeat_remaining = self.heartbeat_timeout - (time.monotonic() - item.last_signal)
            await asyncio.wait({item.future}, timeout=max(0.001, min(0.1, remaining, heartbeat_remaining)))
        return item.future.result()

    async def _settle(self, item: PendingInvocation, reason: str):
        item.uncertain = True
        self.send("tool/cancel", {"taskId": item.task_id,
                                  "invocationId": item.call.invocation_id, "reason": reason})
        try:
            result = await asyncio.wait_for(asyncio.shield(item.future), self.settle_timeout)
            item.uncertain = result.state == "unknown"
            return result
        except asyncio.TimeoutError:
            return None

    def cancel_task(self, task_id: str, reason: str = "cancelled") -> None:
        if not task_id or task_id in self.cancelled_tasks:
            return
        self.cancelled_tasks.add(task_id)
        self.send("tool/cancel", {"taskId": task_id, "reason": reason})

    def progress(self, params: Dict[str, Any]) -> Dict[str, bool]:
        item = self.pending.get(str(params.get("invocationId") or ""))
        stage = params.get("stage")
        if item is None or not item.lifecycle or item.future.done() or params.get("taskId") != item.task_id:
            return {"received": False}
        if stage not in ("queued", "awaiting_approval", "running"):
            return {"received": False}
        if (item.stage == "running" and stage != "running"
                or item.stage == "awaiting_approval" and stage == "queued"):
            return {"received": False}
        if stage == "awaiting_approval" and item.approval_seen and item.stage != stage:
            return {"received": False}
        item.account()
        item.stage = stage
        item.approval_seen = item.approval_seen or stage == "awaiting_approval"
        item.last_signal = time.monotonic()
        item.activity.set(stage)
        self.send("chat/toolProgress", {"taskId": item.task_id, "invocationId": item.call.invocation_id,
                                        "toolCallId": item.call.id, "stage": stage})
        return {"received": True}

    def result(self, params: Dict[str, Any]) -> Dict[str, bool]:
        key = str(params.get("invocationId") or params.get("toolCallId") or "")
        item = self.pending.get(key)
        if item is None or (item.future.done() and not item.uncertain):
            return {"received": False}
        if item.lifecycle and params.get("taskId") != item.task_id:
            return {"received": False}
        ok = params.get("ok") is True
        state = params.get("state") or ("succeeded" if ok else "failed")
        if state not in TERMINAL_STATES | {"unknown"} or (ok != (state == "succeeded")):
            return {"received": False}
        refs = params.get("changeRefs")
        result = ToolResult(tool_call_id=item.call.id, invocation_id=key, ok=ok,
                            content=params.get("result"), error=params.get("error"),
                            error_code=params.get("errorCode"), state=state,
                            change_refs=[value for value in refs if isinstance(value, str)]
                            if isinstance(refs, list) else [], file_revision=params.get("fileRevision"))
        if state == "unknown":
            item.uncertain = True
            result.error_code = "TOOL_RESULT_UNKNOWN"
            if not item.future.done():
                item.future.set_result(result)
            return {"received": True}
        if not item.future.done():
            item.future.set_result(result)
        if item.uncertain:
            item.uncertain = False
            self.send("chat/toolReconciled", {"taskId": item.task_id, "sessionId": item.session_id,
                                              "invocationId": key, "state": state, "ok": ok})
            self.pending.pop(key, None)
        return {"received": True}
