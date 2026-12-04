"""执行身份、远程阶段、取消和旧 Shell 兼容回归。"""

import asyncio
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))

from agent_core import diagnostics
from agent_core.agent.subagent import SubagentTask, SubagentReport
from agent_core.agent.session import SessionManager
from agent_core.agent.execution import ExecutionContext, current_execution
from agent_core.protocol import ChatConfig, Permission, RpcError, ToolCall, ToolDef
from agent_core.tools.remote import SHELL_TOOLS
from agent_core.rpc.server import RpcServer
from agent_core.rpc.tool_execution import LIFECYCLE_CAPABILITY, RemoteCancelled, RemoteExecutions


class TestFileToolContract(unittest.TestCase):
    def test_optional_raw_byte_versions_and_delete_confirmation(self):
        tools = {tool.name: tool for tool in SHELL_TOOLS}
        for name in ("write_file", "edit_file", "delete_file"):
            with self.subTest(tool=name):
                schema = tools[name].parameters
                version = schema["properties"]["expected_hash"]
                self.assertEqual(version["type"], "string")
                self.assertEqual(version["pattern"], "^[a-f0-9]{64}$")
                self.assertNotIn("expected_hash", schema["required"])
                self.assertIn("read_file", tools[name].description)
        self.assertEqual(tools["delete_file"].permission, Permission.CONFIRM)
        self.assertIn("4 MiB", tools["read_file"].description)
        self.assertNotIn("内存快照", tools["revert_file"].description)
        self.assertIn("持久化", tools["revert_file"].description)
        self.assertIn("最后一次成功编辑", tools["revert_file"].description)
        self.assertIn("已 Keep", tools["revert_file"].description)


class TestRemoteExecutions(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.sent = []
        self.capabilities = {LIFECYCLE_CAPABILITY}
        self.service = RemoteExecutions(
            lambda method, params: self.sent.append((method, params)),
            lambda: self.capabilities, accept_timeout=0.2, queue_timeout=0.3,
            approval_timeout=0.3, heartbeat_timeout=0.5, settle_timeout=0.01)
        self.token = current_execution.set(ExecutionContext(
            session_id="session", task_id="task", agent_id="agent", config=ChatConfig()))
        self.tasks = []
        self.cancelled_results = {}

    async def asyncTearDown(self):
        for task in self.tasks:
            if not task.done():
                task.cancel()
        await asyncio.gather(*self.tasks, return_exceptions=True)
        current_execution.reset(self.token)

    async def start(self, call=None, timeout=0.2, task_id="task"):
        call = call or ToolCall(id="call_0", name="edit_file")
        definition = ToolDef(name=call.name, description="", timeout_sec=timeout)
        async def invoke():
            try:
                return await self.service.invoke(call, definition, {
                    "taskId": task_id, "toolName": call.name,
                    "params": call.arguments, "permission": "preview"})
            except RemoteCancelled as exc:
                self.cancelled_results[call.invocation_id] = exc.tool_result
                raise

        task = asyncio.create_task(invoke())
        self.tasks.append(task)
        await asyncio.sleep(0)
        return call, task

    def progress(self, call, stage):
        return self.service.progress({"taskId": "task", "invocationId": call.invocation_id, "stage": stage})

    def result(self, call, **values):
        payload = {"taskId": "task", "invocationId": call.invocation_id, "ok": True, "result": "done"}
        payload.update(values)
        return self.service.result(payload)

    async def test_duplicate_model_ids_are_isolated(self):
        first, a = await self.start()
        second, b = await self.start()
        self.result(second, result="second")
        self.result(first, result="first")
        self.assertEqual((await a).content, "first")
        self.assertEqual((await b).content, "second")
        self.assertEqual((await a).tool_call_id, "call_0")
        self.assertEqual(self.service.pending, {})
        payload = self.sent[0][1]
        self.assertEqual((payload["sessionId"], payload["agentId"]), ("session", "agent"))

    async def test_legacy_shell_uses_unique_wire_id(self):
        self.capabilities.clear()
        call, task = await self.start()
        payload = self.sent[0][1]
        self.assertNotEqual(payload["toolCallId"], call.id)
        self.service.result({"toolCallId": payload["toolCallId"], "ok": True, "result": "legacy"})
        self.assertEqual((await task).tool_call_id, call.id)
        self.assertEqual((await task).content, "legacy")

    async def test_approval_and_queue_do_not_consume_execution_budget(self):
        call, task = await self.start(timeout=0.01)
        self.progress(call, "queued")
        await asyncio.sleep(0.05)
        self.progress(call, "awaiting_approval")
        await asyncio.sleep(0.05)
        self.assertFalse(task.done())
        self.progress(call, "running")
        self.result(call)
        self.assertTrue((await task).ok)

    async def test_heartbeats_do_not_reset_phase_budget(self):
        self.service.queue_timeout = 0.04
        call, task = await self.start()
        for _ in range(12):
            if task.done():
                break
            self.progress(call, "queued")
            await asyncio.sleep(0.01)
        result = await task
        self.assertEqual(result.state, "unknown")
        self.assertTrue(self.service.unresolved("session"))
        self.assertTrue(any(method == "tool/cancel" for method, _ in self.sent))

    async def test_heartbeat_loss_is_unknown_not_failed_write(self):
        self.service.heartbeat_timeout = 0.02
        call, task = await self.start()
        self.progress(call, "queued")
        self.assertEqual((await task).error_code, "TOOL_RESULT_UNKNOWN")
        self.result(call)
        self.assertFalse(self.service.unresolved("session"))
        self.assertEqual(self.sent[-1][0], "chat/toolReconciled")

    async def test_late_result_cannot_complete_a_different_call(self):
        self.service.accept_timeout = 0.01
        first, a = await self.start()
        self.assertEqual((await a).state, "unknown")
        self.result(first)
        second, b = await self.start()
        self.assertFalse(self.result(first)["received"])
        self.assertFalse(b.done())
        self.result(second)
        self.assertTrue((await b).ok)

    async def test_invalid_task_or_regressive_progress_is_rejected(self):
        call, task = await self.start()
        self.assertFalse(self.result(call, taskId="other")["received"])
        self.assertFalse(self.result(call, ok=False, state="succeeded")["received"])
        self.progress(call, "running")
        self.assertFalse(self.progress(call, "queued")["received"])
        self.assertFalse(task.done())
        self.result(call)
        await task
        self.assertFalse(self.result(call)["received"])

    async def test_explicit_unknown_keeps_block_until_reconciled(self):
        call, task = await self.start()
        self.assertTrue(self.result(call, ok=False, state="unknown")["received"])
        self.assertEqual((await task).error_code, "TOOL_RESULT_UNKNOWN")
        self.assertTrue(self.service.unresolved("session"))
        self.assertTrue(self.result(call, ok=False, state="unknown")["received"])
        _, blocked = await self.start(task_id="other-task")
        self.assertEqual((await blocked).state, "not_executed")
        self.assertTrue(self.result(call, state="succeeded")["received"])
        self.assertFalse(self.service.unresolved("session"))
        self.assertEqual(self.sent[-1][0], "chat/toolReconciled")
        self.assertFalse(self.result(call)["received"])

    async def test_approval_cannot_regress_to_queue(self):
        call, task = await self.start()
        self.assertTrue(self.progress(call, "awaiting_approval")["received"])
        self.assertFalse(self.progress(call, "queued")["received"])
        self.result(call)
        await task

    async def test_cancel_send_failure_retains_uncertainty(self):
        call, task = await self.start()
        self.service.send = mock.Mock(side_effect=OSError("broken pipe"))
        task.cancel()
        with self.assertRaises(OSError):
            await task
        self.assertTrue(self.service.unresolved("session"))
        self.service.send = mock.Mock()
        self.result(call, ok=False, state="cancelled")
        self.assertFalse(self.service.unresolved("session"))

    async def test_repeated_invocation_does_not_replace_future(self):
        call, first = await self.start()
        _, second = await self.start(call)
        self.assertEqual((await second).error_code, "DUPLICATE_INVOCATION")
        self.result(call)
        self.assertTrue((await first).ok)
        self.assertEqual(sum(method == "tool/invoke" for method, _ in self.sent), 1)

    async def test_cancel_preserves_committed_result(self):
        call, task = await self.start()
        original_send = self.service.send

        def send(method, params):
            original_send(method, params)
            if method == "tool/cancel":
                self.result(call, result="already committed")

        self.service.send = send
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        result = self.cancelled_results[call.invocation_id]
        self.assertTrue(result.ok)
        self.assertEqual(result.state, "succeeded")

    async def test_cancel_without_ack_blocks_future_side_effects(self):
        call, task = await self.start()
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertEqual(self.cancelled_results[call.invocation_id].state, "unknown")
        _, retry = await self.start(task_id="another-task")
        self.assertEqual((await retry).error_code, "TOOL_RESULT_UNKNOWN")
        self.assertEqual(sum(method == "tool/invoke" for method, _ in self.sent), 1)

    async def test_task_cancel_is_idempotent_and_stops_unsent_calls(self):
        self.service.cancel_task("task")
        self.service.cancel_task("task")
        _, task = await self.start()
        self.assertEqual((await task).state, "not_executed")
        self.assertEqual(len(self.sent), 1)

    def test_command_budget_is_clamped(self):
        definition = ToolDef(name="run_command", description="")
        for value, expected in [(None, 120), (600, 600), (999, 600), (-1, 1), (float("nan"), 120)]:
            call = ToolCall(id="c", name="run_command", arguments={"timeout_sec": value})
            self.assertEqual(self.service.execution_timeout(call, definition), expected)


class TestServerLifecycle(unittest.IsolatedAsyncioTestCase):
    def server(self):
        server = object.__new__(RpcServer)
        server._tasks = {}
        server._task_sessions = {}
        server._cancelling_tasks = set()
        server._shell_capabilities = set()
        server._send_notification = mock.Mock()
        server.executions = RemoteExecutions(server._send_notification, lambda: set())
        server.config = ChatConfig(model="frozen")
        server.sessions = SessionManager()
        server._run_task = mock.AsyncMock()
        return server

    async def test_subagent_lifecycle_diagnostics_does_not_interrupt_execution(self):
        server = self.server()
        server.teams = mock.Mock()
        server.teams.active_team.return_value = None
        task = SubagentTask(id="worker", goal="核对", role="general")
        trace = mock.Mock()
        token = diagnostics.bind(trace)
        try:
            await server._on_subagent_event("start", task)
            await server._on_subagent_event("end", task, SubagentReport(task_id="worker", ok=True, summary="完成"))
        finally:
            diagnostics.reset(token)
        events = server._send_notification.call_args_list
        self.assertEqual([call.args[1]["kind"] for call in events], ["start", "end"])
        self.assertTrue(events[-1].args[1]["ok"])
        self.assertEqual([call.args[0] for call in trace.event.call_args_list], ["subagent", "subagent"])
        self.assertEqual([call.kwargs["eventKind"] for call in trace.event.call_args_list], ["start", "end"])

    async def test_confirmation_timeouts_with_diagnostics_withdraw_cards(self):
        server = self.server()
        server._pending_confirms = {}
        server._shell_capabilities = {"team"}
        with mock.patch("agent_core.rpc.server.CONFIRM_TIMEOUT", 0.001):
            self.assertFalse(await server._confirm_via_shell("demo", "tool", {}))
            self.assertFalse(await server._preapprove_via_shell({"plan": "test"}))
        self.assertEqual(server._pending_confirms, {})
        methods = [call.args[0] for call in server._send_notification.call_args_list]
        self.assertEqual(methods, ["agent/confirm", "agent/confirmWithdraw"] * 2)

    async def test_notification_tool_result_is_consumed(self):
        server = self.server()
        call = ToolCall(id="c", name="read_file")
        task = asyncio.create_task(server.executions.invoke(
            call, ToolDef(name="read_file", description=""), {"taskId": "t", "permission": "auto"}))
        await asyncio.sleep(0)
        await server._dispatch({"method": "tool/result", "params": {
            "toolCallId": call.invocation_id, "ok": True, "result": "notification"}})
        self.assertEqual((await task).content, "notification")

    async def test_session_busy_and_config_snapshot(self):
        server = self.server()
        result = await server._chat_start({"sessionId": "s", "message": "hello"})
        task = server._tasks[result["taskId"]]
        with self.assertRaises(RpcError) as caught:
            await server._chat_start({"sessionId": "s", "message": "again"})
        self.assertEqual(caught.exception.code, "SESSION_BUSY")
        server.config.model = "changed"
        await task
        config = server._run_task.call_args.args[-1]
        self.assertEqual(config.model, "frozen")
        other = await server._chat_start({"sessionId": "other", "message": "hello"})
        await server._tasks[other["taskId"]]


if __name__ == "__main__":
    unittest.main()
