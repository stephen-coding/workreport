"""Parallel tool scheduler.

All tool calls returned in one LLM response are executed concurrently (bounded
by ``tool_concurrency`` and each tool's own timeout). Failing or timing-out
branches produce error results instead of propagating exceptions.
"""

import asyncio
import logging
import time
from typing import Awaitable, Callable, List, Optional

from agent_core import diagnostics
from agent_core.agent.execution import activity, wait_active
from agent_core.protocol import ErrorCode, ToolCall, ToolEffect, ToolResult
from agent_core.tools.registry import ToolRegistry

LOGGER = logging.getLogger(__name__)

StartCallback = Callable[[ToolCall], Awaitable[None]]
EndCallback = Callable[[ToolCall, ToolResult], Awaitable[None]]

# How many tool names an "unknown tool" error may advertise.
# 未知工具报错里最多列出多少个可用工具名。
MAX_NAME_HINTS = 12

# Tools that pause the turn and wait for a human. They never share a round with
# anything else: asking the user while an edit is already running means the file has
# changed before the answer arrives.
# 需要等人回答的工具。它们独占一轮：否则用户还在选，文件已经被改了。
INTERACTIVE_TOOLS = frozenset({"ask_user"})


def unknown_tool_error(registry: ToolRegistry, name: str) -> str:
    """Name the tools that do exist.

    A bare "未知工具: bash" leaves the model with nothing to correct against, so it
    keeps inventing names (bash / Grep / Read ...) until the iteration budget is
    gone. Listing the real names turns the error into a self-correcting hint.
    只报“未知工具: bash”等于让模型盲猜；把真实工具名列出来，它才能一次改对。
    """
    names = registry.names()
    hint = ", ".join(names[:MAX_NAME_HINTS])
    if len(names) > MAX_NAME_HINTS:
        hint += " 等 %d 个" % len(names)
    return "未知工具: %s。可用工具: %s" % (name, hint or "无")


class ToolScheduler:
    def __init__(self, registry: ToolRegistry, max_concurrency: int = 4) -> None:
        self.registry = registry
        self.max_concurrency = max(1, max_concurrency)

    async def run_parallel(
        self,
        calls: List[ToolCall],
        on_start: Optional[StartCallback] = None,
        on_end: Optional[EndCallback] = None,
    ) -> List[ToolResult]:
        semaphore = asyncio.Semaphore(self.max_concurrency)
        diagnostics.emit("tools_batch", count=len(calls),
                         names=diagnostics.brief([call.name for call in calls]))

        async def finish(call: ToolCall, result: ToolResult) -> ToolResult:
            result.invocation_id = call.invocation_id
            if result.state is None:
                result.state = "succeeded" if result.ok else "failed"
            if on_end is not None:
                await on_end(call, result)
            return result

        async def skipped(call: ToolCall, code: str, message: str) -> ToolResult:
            return await finish(call, ToolResult(tool_call_id=call.id, ok=False,
                                                error=message, error_code=code, state="skipped"))

        async def run_one(call: ToolCall) -> ToolResult:
            tool_def = self.registry.get(call.name)
            if tool_def is None:
                error = unknown_tool_error(self.registry, call.name)
                LOGGER.warning("unknown tool %r requested; available: %s", call.name,
                               ", ".join(self.registry.names()[:MAX_NAME_HINTS]) or "none")
                self._record(call.name, False, None, 0, "unknown tool")
                return await finish(call, ToolResult(tool_call_id=call.id, ok=False,
                                                     error=error, error_code=ErrorCode.TOOL_NOT_FOUND))
            handler = self.registry.handler(call.name)
            if handler is None:
                LOGGER.warning("tool %s has no handler", call.name)
                self._record(call.name, False, None, 0, "no handler")
                return await finish(call, ToolResult(tool_call_id=call.id, ok=False,
                                                     error="工具未实现: " + call.name))

            async with semaphore:
                if on_start is not None:
                    await on_start(call)
                started = time.monotonic()
                # One INFO line per call so a broken round is visible in core-*.log
                # even when nobody opens the JSONL trace.
                # 每次调用打一行 INFO：不翻 JSONL 也能看出哪一步断了。
                LOGGER.info("tool %s start (call=%s remote=%s timeout=%gs)", call.name,
                            call.id, getattr(tool_def, "remote", False), tool_def.timeout_sec)
                diagnostics.emit("tool_start", tool=call.name, call=call.id,
                                 remote=getattr(tool_def, "remote", False),
                                 args=diagnostics.brief(call.arguments))
                async def execute_local():
                    if call.name in ("subagent_dispatch", "team_dispatch"):
                        return await handler(call)
                    with activity():
                        return await handler(call)

                error_text = ""
                try:
                    if getattr(handler, "manages_timeout", False):
                        result = await handler(call)
                    else:
                        result = await wait_active(execute_local(), timeout=tool_def.timeout_sec)
                except asyncio.TimeoutError:
                    error_text = "工具执行超时（%g 秒）" % tool_def.timeout_sec
                    LOGGER.warning("tool %s timed out after %gs (remote=%s)",
                                   call.name, tool_def.timeout_sec,
                                   getattr(tool_def, "remote", False))
                    diagnostics.emit("tool_timeout", tool=call.name, call=call.id,
                                     timeoutSec=tool_def.timeout_sec,
                                     remote=getattr(tool_def, "remote", False))
                    result = ToolResult(tool_call_id=call.id, ok=False, error=error_text,
                                        error_code=ErrorCode.TOOL_TIMEOUT)
                except asyncio.CancelledError as exc:
                    result = getattr(exc, "tool_result", None) or ToolResult(
                        tool_call_id=call.id, ok=False, error="工具已取消",
                        error_code=ErrorCode.CANCELLED, state="cancelled")
                    await finish(call, result)
                    raise
                except Exception as exc:  # pragma: no cover - defensive
                    error_text = str(exc)
                    LOGGER.exception("tool %s failed", call.name)
                    result = ToolResult(tool_call_id=call.id, ok=False, error=error_text)
                elapsed_ms = int((time.monotonic() - started) * 1000)

            self._record(call.name, result.ok, result.content, elapsed_ms, result.error)
            return await finish(call, result)

        def effect(call: ToolCall) -> ToolEffect:
            definition = self.registry.get(call.name)
            return definition.effect if definition is not None else ToolEffect.SIDE_EFFECT

        interactive = [index for index, call in enumerate(calls)
                       if call.name in INTERACTIVE_TOOLS or effect(call) == ToolEffect.INTERACTIVE]
        if interactive:
            results: List[Optional[ToolResult]] = [None] * len(calls)
            for index in interactive:
                results[index] = await run_one(calls[index])
            for index, call in enumerate(calls):
                if results[index] is None:
                    results[index] = await skipped(call, ErrorCode.DEFERRED_AFTER_ASK,
                                                  "用户已回答提问，请根据答案重新规划并发起调用。")
            return list(results)

        results = []
        index = 0
        failed_barrier = False
        while index < len(calls):
            call = calls[index]
            if failed_barrier:
                results.append(await skipped(call, ErrorCode.SKIPPED_AFTER_FAILURE,
                                             "前序副作用操作失败；已保留成功改动，请重新读取并规划。"))
                index += 1
            elif effect(call) == ToolEffect.READ_ONLY:
                end = index + 1
                while end < len(calls) and effect(calls[end]) == ToolEffect.READ_ONLY:
                    end += 1
                results.extend(await asyncio.gather(*(run_one(item) for item in calls[index:end])))
                index = end
            else:
                result = await run_one(call)
                results.append(result)
                failed_barrier = not result.ok
                index += 1
        return results

    @staticmethod
    def _record(tool: str, ok: bool, content: Optional[str], elapsed_ms: int,
                error: Optional[str]) -> None:
        """Count the call on the task trace and log the outcome once."""
        trace = diagnostics.current()
        if trace is not None:
            trace.count("toolCalls")
            if not ok:
                trace.fail(tool)
        if ok:
            LOGGER.info("tool %s ok in %dms", tool, elapsed_ms)
        else:
            LOGGER.warning("tool %s failed in %dms: %s", tool, elapsed_ms,
                           diagnostics.brief(error))
        diagnostics.emit("tool_end", tool=tool, ok=ok, ms=elapsed_ms,
                         out=diagnostics.brief(content) if ok else None,
                         error=None if ok else diagnostics.brief(error))
