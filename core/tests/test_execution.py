"""父代理活跃预算与嵌套等待：并行等待不重复扣减，取消等待收尾。"""

import asyncio
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))

from agent_core.agent.execution import ActiveBudget, activity, waiting, wait_active
from agent_core.agent.loop import run_chat
from agent_core.agent.session import Session
from agent_core.llm.base import ChatResult
from agent_core.protocol import ChatConfig, Role, ToolCall, ToolDef, ToolResult
from agent_core.tools.registry import ToolRegistry


class TestBudget(unittest.TestCase):
    def test_all_waiting_pauses_but_one_running_counts(self):
        with mock.patch("agent_core.agent.execution.time.monotonic", return_value=0) as clock:
            budget = ActiveBudget(10)
            budget.activities = {"a": "queued", "b": "awaiting_approval"}
            clock.return_value = 100
            budget.refresh()
            self.assertEqual(budget.remaining, 10)
            budget.activities["b"] = "running"
            clock.return_value = 103
            budget.refresh()
            self.assertEqual(budget.remaining, 7)
            budget.activities.clear()
            clock.return_value = 105
            budget.refresh()
            self.assertEqual(budget.remaining, 5)


class TestActiveExecution(unittest.IsolatedAsyncioTestCase):
    async def test_nested_waiting_outlives_both_budgets(self):
        async def leaf():
            with activity():
                with waiting():
                    await asyncio.sleep(0.15)
            return "done"

        result = await wait_active(wait_active(leaf(), 0.05), 0.05)
        self.assertEqual(result, "done")

    async def test_parallel_running_leaf_prevents_pause(self):
        cleaned = []

        async def leaf(stage):
            try:
                with activity(stage):
                    await asyncio.sleep(1)
            finally:
                cleaned.append(stage)

        async def parent():
            await asyncio.gather(leaf("queued"), leaf("running"))

        with self.assertRaises(asyncio.TimeoutError):
            await wait_active(parent(), 0.04)
        self.assertCountEqual(cleaned, ["queued", "running"])

    async def test_cancel_awaits_cleanup(self):
        ready = asyncio.Event()
        cleaned = asyncio.Event()

        async def leaf():
            try:
                ready.set()
                with activity("awaiting_approval"):
                    await asyncio.sleep(10)
            finally:
                await asyncio.sleep(0.02)
                cleaned.set()

        task = asyncio.create_task(wait_active(leaf(), 1))
        await ready.wait()
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertTrue(cleaned.is_set())

    async def test_model_ids_normalized_before_history_and_new_execution_each_round(self):
        registry = ToolRegistry()
        seen = []

        async def handler(call):
            seen.append(call)
            return ToolResult(tool_call_id=call.id, ok=True, content=call.id)

        registry.register(ToolDef(name="read_file", description=""), handler)
        repeated = ToolCall(id="call_0", name="read_file")
        provider = mock.Mock()
        provider.consume_notice.return_value = None
        provider.chat_stream = mock.AsyncMock(side_effect=[
            ChatResult(content="", tool_calls=[repeated, repeated, ToolCall(id="", name="read_file")]),
            ChatResult(content="", tool_calls=[repeated]),
            ChatResult(content="done"),
        ])
        session = Session("s")
        await run_chat(session, "test", ChatConfig(), provider, mock.AsyncMock(), registry=registry)
        self.assertEqual(len({call.id for call in seen[:3]}), 3)
        self.assertEqual(len({call.invocation_id for call in seen}), 4)
        assistants = [m for m in session.messages if m.tool_calls]
        replies = [m for m in session.messages if m.role == Role.TOOL]
        self.assertEqual([call.id for m in assistants for call in m.tool_calls],
                         [reply.tool_call_id for reply in replies])
        self.assertEqual(repeated.id, "call_0")


if __name__ == "__main__":
    unittest.main()
