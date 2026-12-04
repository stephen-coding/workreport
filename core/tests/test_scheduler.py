"""Tests for the parallel tool scheduler."""

import asyncio
import os
import sys
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))

from agent_core.agent.scheduler import ToolScheduler  # noqa: E402
from agent_core.protocol import Permission, ToolCall, ToolDef, ToolResult  # noqa: E402
from agent_core.tools.registry import ToolRegistry  # noqa: E402


def _tool_def(name: str, timeout: float = 5.0) -> ToolDef:
    return ToolDef(name=name, description=name, permission=Permission.AUTO,
                       timeout_sec=timeout, effect="read_only")


class TestScheduler(unittest.IsolatedAsyncioTestCase):
    async def test_runs_tools_in_parallel(self):
        registry = ToolRegistry()

        async def slow_handler(call: ToolCall) -> ToolResult:
            await asyncio.sleep(0.1)
            return ToolResult(tool_call_id=call.id, ok=True, content="done:" + call.name)

        registry.register(_tool_def("slow"), slow_handler)
        scheduler = ToolScheduler(registry, max_concurrency=4)

        calls = [ToolCall(id="c%d" % i, name="slow") for i in range(4)]
        started = time.monotonic()
        results = await scheduler.run_parallel(calls)
        elapsed = time.monotonic() - started

        self.assertEqual(len(results), 4)
        self.assertTrue(all(r.ok for r in results))
        self.assertLess(elapsed, 0.35, "tools should run concurrently")

    async def test_unknown_tool_returns_error(self):
        scheduler = ToolScheduler(ToolRegistry())
        results = await scheduler.run_parallel([ToolCall(id="c1", name="nope")])
        self.assertFalse(results[0].ok)
        self.assertIn("未知工具", results[0].error)

    async def test_timeout_is_isolated(self):
        registry = ToolRegistry()

        async def slow_handler(call: ToolCall) -> ToolResult:
            await asyncio.sleep(1.0)
            return ToolResult(tool_call_id=call.id, ok=True)

        async def fast_handler(call: ToolCall) -> ToolResult:
            return ToolResult(tool_call_id=call.id, ok=True, content="fast")

        registry.register(_tool_def("slow", timeout=0.1), slow_handler)
        registry.register(_tool_def("fast", timeout=5.0), fast_handler)
        scheduler = ToolScheduler(registry, max_concurrency=4)

        results = await scheduler.run_parallel([
            ToolCall(id="c1", name="slow"),
            ToolCall(id="c2", name="fast"),
        ])

        self.assertFalse(results[0].ok)
        self.assertTrue(results[1].ok)
        self.assertEqual(results[1].content, "fast")

    async def test_start_and_end_callbacks(self):
        registry = ToolRegistry()
        events = []

        async def handler(call: ToolCall) -> ToolResult:
            return ToolResult(tool_call_id=call.id, ok=True, content="x")

        registry.register(_tool_def("t"), handler)
        scheduler = ToolScheduler(registry)

        async def on_start(call):
            events.append(("start", call.id))

        async def on_end(call, result):
            events.append(("end", call.id, result.ok))

        await scheduler.run_parallel([ToolCall(id="c1", name="t")],
                                     on_start=on_start, on_end=on_end)
        self.assertEqual(events, [("start", "c1"), ("end", "c1", True)])

    async def test_edits_are_ordered_barriers(self):
        registry = ToolRegistry()
        events = []
        content = []

        async def handler(call):
            events.append("start:" + call.id)
            await asyncio.sleep(0.02 if call.id == "a" else 0)
            if call.name == "edit_file":
                content.append(call.arguments["path"])
            if call.name == "run_command":
                self.assertEqual(content, ["a.py", "b.py", "c.py"])
            events.append("end:" + call.id)
            return ToolResult(tool_call_id=call.id, ok=True)

        registry.register(_tool_def("read_file"), handler)
        for name in ("edit_file", "run_command"):
            registry.register(ToolDef(name=name, description=name), handler)
        calls = [ToolCall(id="read", name="read_file")]
        calls += [ToolCall(id=key, name="edit_file", arguments={"path": key + ".py"})
                  for key in ("a", "b", "c")]
        calls.append(ToolCall(id="verify", name="run_command"))
        results = await ToolScheduler(registry).run_parallel(calls)
        self.assertTrue(all(result.ok for result in results))
        self.assertEqual(events, [item for call in calls
                                  for item in ("start:" + call.id, "end:" + call.id)])

    async def test_same_file_dependent_edits(self):
        registry = ToolRegistry()
        text = ["before"]

        async def edit(call):
            await asyncio.sleep(0.02 if call.arguments["old"] == "before" else 0)
            ok = text[0] == call.arguments["old"]
            if ok:
                text[0] = call.arguments["new"]
            return ToolResult(tool_call_id=call.id, ok=ok)

        registry.register(ToolDef(name="edit_file", description="edit"), edit)
        calls = [ToolCall(id="a", name="edit_file", arguments={"old": "before", "new": "middle"}),
                 ToolCall(id="b", name="edit_file", arguments={"old": "middle", "new": "after"})]
        results = await ToolScheduler(registry).run_parallel(calls)
        self.assertTrue(all(result.ok for result in results))
        self.assertEqual(text[0], "after")

    async def test_duplicate_model_ids_do_not_overwrite_results(self):
        registry = ToolRegistry()

        async def read(call):
            return ToolResult(tool_call_id=call.id, ok=True, content=call.arguments["path"])

        registry.register(_tool_def("read_file"), read)
        calls = [ToolCall(id="call_0", name="read_file", arguments={"path": path})
                 for path in ("first", "second")]
        results = await ToolScheduler(registry).run_parallel(calls)
        self.assertEqual([result.content for result in results], ["first", "second"])

    async def test_failed_write_defers_remaining_calls(self):
        registry = ToolRegistry()
        executed = []

        async def write(call):
            executed.append(call.id)
            return ToolResult(tool_call_id=call.id, ok=False, error="disk full")

        registry.register(ToolDef(name="edit_file", description="edit"), write)
        calls = [ToolCall(id=str(index), name="edit_file") for index in range(3)]
        results = await ToolScheduler(registry).run_parallel(calls)
        self.assertEqual(executed, ["0"])
        self.assertEqual(results[1].error_code, "SKIPPED_AFTER_FAILURE")
        self.assertEqual(results[2].error_code, "SKIPPED_AFTER_FAILURE")

    async def test_question_defers_stale_edits(self):
        registry = ToolRegistry()
        executed = []

        async def handler(call):
            executed.append(call.name)
            return ToolResult(tool_call_id=call.id, ok=True)

        for name in ("ask_user", "edit_file"):
            registry.register(ToolDef(name=name, description=name), handler)
        results = await ToolScheduler(registry).run_parallel([
            ToolCall(id="edit", name="edit_file"), ToolCall(id="ask", name="ask_user")])
        self.assertEqual(executed, ["ask_user"])
        self.assertEqual(results[0].error_code, "DEFERRED_AFTER_ASK")
        self.assertTrue(results[1].ok)

    async def test_execution_ids_are_unique_and_not_serialized(self):
        calls = [ToolCall(id="call_0", name="read_file") for _ in range(2)]
        self.assertNotEqual(calls[0].invocation_id, calls[1].invocation_id)
        self.assertNotIn("invocation_id", calls[0].model_dump())


if __name__ == "__main__":
    unittest.main()
