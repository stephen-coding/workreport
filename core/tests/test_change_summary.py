"""摘要协议、持久化、消息反馈与历史删除保护；不读取项目文件。"""

import asyncio
import copy
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))

from agent_core.agent.change_summary import REVIEW_CAPABILITY, normalize_summary, review_context
from agent_core.agent.execution import ExecutionContext, current_execution
from agent_core.agent.loop import run_chat
from agent_core.agent.session import Session, SessionManager
from agent_core.agent.store import SessionStore
from agent_core.llm.base import ChatResult
from agent_core.protocol import ChatConfig, Message, Role, RpcError
from agent_core.rpc.change_review import ChangeSummaries
from agent_core.rpc.server import RpcServer
from agent_core.rpc.tool_execution import RemoteExecutions


def summary(revision=2, status="pending", count=1):
    return {"revision": revision, "changeSets": [{"id": "set", "revision": revision,
             "closed": status in ("kept", "undone", "net_zero")}], "changes": [
        {"id": "file-%d" % i, "changeSetId": "set", "path": "src/中文%d.py" % i,
         "kind": "modified", "status": status, "revision": revision,
         "addedLines": None, "deletedLines": None} for i in range(count)]}


def page(value=None, **kwargs):
    value = copy.deepcopy(value if value is not None else summary())
    return dict(sessionId="session", snapshotId="snapshot-%d" % value["revision"],
                page=0, last=True, **value, **kwargs)


def delta(revision=3, status="undone"):
    value = summary(revision, status)
    return {"sessionId": "session", "revision": revision, "changeSetId": "set",
            "changeSetRevision": revision, "closed": value["changeSets"][0]["closed"],
            "changes": value["changes"]}


class TestChangeSummaries(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.store = SessionStore(self.temp.name)
        self.sessions = SessionManager(self.store)
        self.capabilities = {REVIEW_CAPABILITY}
        self.now = 0
        self.sync = ChangeSummaries(self.sessions, lambda: self.capabilities, lambda: self.now)

    def receive(self, value=None):
        return self.sync.receive("changes/snapshot", page(value))

    def test_shared_shell_summary_contract_and_pagination(self):
        fixture_path = os.path.join(os.path.dirname(__file__), "..", "..", "tests", "fixtures", "change-ledger-v1.json")
        with open(fixture_path, encoding="utf-8") as source:
            fixture = json.load(source)
        for item in fixture["summaryCases"]:
            with self.subTest(state=item["name"]):
                value = summary(item["revision"], item["status"])
                self.assertEqual(value["changeSets"][0]["closed"], item["closed"])
                payload = page(value)
                payload["sessionId"] = item["name"]
                self.assertTrue(self.sync.receive("changes/snapshot", payload)["complete"])
                self.assertEqual(self.store.load(item["name"]).review_summary, normalize_summary(value))
        for count in fixture["summaryPageSizes"]:
            with self.subTest(count=count):
                value = summary(count=count)
                if not count:
                    value["changeSets"] = []
                # 与 Shell 相同：先传集合，文件填满剩余的 100 项页。
                rows = [("changeSets", row) for row in value["changeSets"]] + [("changes", row) for row in value["changes"]]
                chunks = [rows[i:i + 100] for i in range(0, len(rows), 100)] or [[]]
                for index, chunk in enumerate(chunks):
                    payload = {"sessionId": "pages-%d" % count, "snapshotId": "shared", "revision": value["revision"],
                               "page": index, "last": index == len(chunks) - 1,
                               "changeSets": [row for kind, row in chunk if kind == "changeSets"],
                               "changes": [row for kind, row in chunk if kind == "changes"]}
                    self.assertEqual(self.sync.receive("changes/snapshot", payload)["complete"], payload["last"])
                self.assertEqual(self.store.load("pages-%d" % count).review_summary, normalize_summary(value))

    def test_summary_only_session_persists_and_stays_out_of_search_text(self):
        self.receive()
        restored = self.store.load("session")
        self.assertEqual(restored.review_summary, summary())
        self.assertEqual(restored.messages, [])
        self.assertEqual(list(self.store.iter_documents())[0]["content"], "")
        payload = json.loads(self.store._path("session").read_text(encoding="utf-8"))
        self.assertEqual(payload["version"], 4)
        detail = self.sessions.detail("session")
        detail["reviewSummary"]["changes"].clear()
        self.assertEqual(len(restored.review_summary["changes"]), 1)
        self.assertEqual(len(self.sessions.get("session").review_summary["changes"]), 1)

    def test_old_session_without_summary_remains_compatible(self):
        session = Session("session")
        session.append(Message(role=Role.USER, content="hello"))
        self.store.save(session)
        path = self.store._path("session")
        data = json.loads(path.read_text(encoding="utf-8"))
        data.pop("reviewSummary")
        data["version"] = 3
        path.write_text(json.dumps(data), encoding="utf-8")
        restored = self.store.load("session")
        self.assertIsNone(restored.review_summary)
        self.assertFalse(restored.review_error)
        self.assertEqual(restored.messages[0].content, "hello")

    def test_paged_snapshot_replaces_only_after_last_page(self):
        self.receive(summary(1))
        first = page(summary(2, count=100))
        first["changes"] = first["changes"][:99]
        first["last"] = False
        self.assertFalse(self.sync.receive("changes/snapshot", first)["complete"])
        self.assertFalse(self.sync.receive("changes/snapshot", first)["complete"])
        self.assertEqual(self.sessions.get("session").review_summary["revision"], 1)
        with self.assertRaisesRegex(RpcError, "核对"):
            self.sync.require_ready("session")
        last = {**first, "page": 1, "last": True, "changeSets": [], "changes": summary(2, count=100)["changes"][99:]}
        self.assertTrue(self.sync.receive("changes/snapshot", last)["complete"])
        self.assertTrue(self.sync.receive("changes/snapshot", last)["complete"])
        self.assertEqual(len(self.store.load("session").review_summary["changes"]), 100)
        self.sync.require_ready("session", 2)

    def test_late_old_snapshot_does_not_replace_newer_stream(self):
        self.receive(summary(1))
        first = {**page(summary(3)), "last": False}
        self.sync.receive("changes/snapshot", first)
        self.assertFalse(self.receive(summary(2))["received"])
        last = {**first, "page": 1, "last": True, "changeSets": [], "changes": []}
        self.sync.receive("changes/snapshot", last)
        self.sync.require_ready("session", 3)

    def test_reconnect_requires_full_snapshot_even_with_saved_state(self):
        self.receive()
        self.sync.reset()
        with self.assertRaises(RpcError):
            self.sync.require_ready("session", 2)
        with self.assertRaises(RpcError):
            self.sync.receive("changes/update", delta())
        self.receive()
        self.sync.require_ready("session", 2)
        with self.assertRaises(RpcError):
            self.sync.require_ready("session", True)
        with self.assertRaises(RpcError):
            self.sync.require_ready("session", 1)

    def test_snapshot_timeout_preserves_previous_complete_state(self):
        self.receive()
        self.sync.receive("changes/snapshot", {**page(summary(3)), "last": False})
        self.now = 121
        with self.assertRaises(RpcError):
            self.sync.require_ready("session")
        self.assertEqual(self.sessions.get("session").review_summary, summary())
        self.assertFalse(self.sync.pending)

    def test_incremental_undo_and_duplicate_are_persistent_and_monotonic(self):
        self.receive()
        self.sync.receive("changes/update", delta())
        self.sync.receive("changes/update", delta())
        self.assertFalse(self.receive(summary(1))["received"])
        self.assertFalse(self.sync.receive("changes/update", delta(2))["received"])
        self.assertEqual(self.store.load("session").review_summary, summary(3, "undone"))
        with self.assertRaises(RpcError):
            self.sync.receive("changes/update", delta(4, "pending"))
        self.assertEqual(self.sessions.get("session").review_summary, summary(3, "undone"))

    def test_same_revision_different_content_and_row_rollback_rejected(self):
        self.receive()
        bad = page(summary(2, "kept"))
        bad["snapshotId"] = "new-id"
        with self.assertRaises(RpcError):
            self.sync.receive("changes/snapshot", bad)
        bad = summary(3)
        bad["changes"][0]["revision"] = 1
        with self.assertRaises(RpcError):
            self.receive(bad)
        self.assertEqual(self.sessions.get("session").review_summary, summary())

    def test_missing_duplicate_or_conflicting_pages_do_not_replace_cache(self):
        for mutation in ("missing", "duplicate-id", "different-repeat", "wrong-stream"):
            with self.subTest(mutation=mutation):
                self.sync.reset()
                first = {**page(summary(3)), "last": False}
                self.sync.receive("changes/snapshot", first)
                last = {**first, "last": True, "page": 1, "changeSets": []}
                if mutation == "missing":
                    last["page"] = 2
                elif mutation == "different-repeat":
                    last["page"] = 0
                elif mutation == "wrong-stream":
                    last["snapshotId"] = "other"
                with self.assertRaises(RpcError):
                    self.sync.receive("changes/snapshot", last)
                self.assertIsNone(self.sessions.get("session").review_summary)

    def test_field_whitelist_path_numbers_and_limits(self):
        cases = []
        for key, value in (("path", "../outside"), ("path", "C:/secret"), ("path", "a\\b"),
                           ("path", "a\ncommand"), ("revision", True), ("addedLines", -1),
                           ("status", []), ("id", []), ("kind", "unknown"), ("before", {"bytes": "secret"})):
            item = summary()
            item["changes"][0][key] = value
            cases.append(item)
        cases.append({**summary(), "blobRef": "secret"})
        for value in cases:
            with self.subTest(value=value):
                with self.assertRaises(RpcError):
                    normalize_summary(value)
        with self.assertRaises(RpcError):
            self.receive(summary(count=100))
        self.assertIsNone(self.sessions.get("session"))

    def test_save_failure_keeps_old_memory_and_disk_not_ready(self):
        self.receive()
        with mock.patch.object(self.store, "save", side_effect=OSError("disk full")):
            with self.assertRaisesRegex(RpcError, "保存失败"):
                self.sync.receive("changes/update", delta())
        self.assertEqual(self.store.load("session").review_summary, summary())
        self.assertEqual(self.sessions.get("session").review_summary, summary())
        with self.assertRaises(RpcError):
            self.sync.require_ready("session")
        self.receive(summary(3, "undone"))
        self.sync.require_ready("session", 3)

    def test_corrupt_saved_summary_blocks_delete_and_preserves_original_until_resync(self):
        self.receive()
        path = self.store._path("session")
        data = json.loads(path.read_text(encoding="utf-8"))
        data["reviewSummary"]["changes"][0]["before"] = "not allowed"
        path.write_text(json.dumps(data), encoding="utf-8")
        original = path.read_bytes()
        self.sessions = SessionManager(self.store)
        session = self.sessions.get_or_create("session")
        self.assertTrue(session.review_error)
        with self.assertRaises(RpcError):
            self.sessions.delete("session")
        with self.assertRaises(RpcError):
            self.store.save(session)
        self.assertEqual(path.read_bytes(), original)
        self.sessions.set_review_summary("session", summary(3, "kept"))
        self.assertFalse(session.review_error)
        self.assertGreater(self.sessions.delete("session"), 0)

    def test_pending_blocks_delete_after_restart_without_changing_other_session(self):
        for status in ("pending", "conflict", "prepared", "recovery_conflict"):
            with self.subTest(status=status):
                self.sessions.set_review_summary("session", summary(status=status))
                restarted = SessionManager(self.store)
                with self.assertRaisesRegex(RpcError, "待处理变更"):
                    restarted.delete("session")
                self.assertIsNotNone(self.store.load("session"))
        self.sessions.set_review_summary("other", summary(4, "undone"))
        self.assertGreater(self.sessions.delete("other"), 0)
        self.assertIsNotNone(self.store.load("session"))

    def test_unnegotiated_messages_are_rejected(self):
        self.capabilities.clear()
        with self.assertRaises(RpcError):
            self.receive()
        self.assertEqual(self.sessions.list_sessions(), [])

    def test_prompt_bounded_and_undo_is_explicit(self):
        text = review_context(summary(3, "undone", 200))
        self.assertIn("必须重新 read_file", text)
        self.assertIn("用户已撤销", text)
        self.assertIn("未展开", text)
        self.assertLess(len(text), 12100)


class TestChangeSummaryRpc(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        server = object.__new__(RpcServer)
        server.sessions = SessionManager(SessionStore(self.temp.name))
        server._shell_capabilities = {REVIEW_CAPABILITY}
        server.change_summaries = ChangeSummaries(server.sessions, lambda: server._shell_capabilities)
        server._tasks, server._task_sessions, server._cancelling_tasks = {}, {}, set()
        server._send_notification = mock.Mock()
        server.executions = RemoteExecutions(server._send_notification, lambda: server._shell_capabilities)
        server.config = ChatConfig()
        server._run_task = mock.AsyncMock()
        self.server = server

    async def test_start_requires_synced_exact_revision_and_preserves_old_shell(self):
        server = self.server
        for extra in ({}, {"reviewRevision": 2}):
            with self.assertRaises(RpcError):
                await server._chat_start({"sessionId": "session", "message": "continue", **extra})
        await server._handle_request("changes/snapshot", page(summary(3, "undone")))
        result = await server._chat_start({"sessionId": "session", "message": "continue", "reviewRevision": 3})
        await server._tasks[result["taskId"]]
        self.assertEqual(server._run_task.call_args.args[1].review_summary, summary(3, "undone"))
        server._shell_capabilities.clear()
        result = await server._chat_start({"sessionId": "legacy", "message": "continue"})
        await server._tasks[result["taskId"]]

    async def test_invalid_notification_reports_error_without_crashing_loop(self):
        await self.server._handle_notification("changes/snapshot", {"sessionId": "session", "bytes": "secret"})
        method, params = self.server._send_notification.call_args.args
        self.assertEqual(method, "changes/error")
        self.assertEqual(params["error"]["code"], "PROTOCOL_ERROR")
        self.assertNotIn("secret", json.dumps(params))
        self.assertEqual(await self.server._handle_request("ping", {}), {"pong": True})

    async def test_delete_blocks_pending_busy_and_unsynced_before_cancelling(self):
        server = self.server
        await server._handle_request("changes/snapshot", page())
        with mock.patch.object(server, "_cancel_session_tasks") as cancel:
            with self.assertRaises(RpcError):
                await server._handle_request("session/delete", {"sessionId": "session"})
            cancel.assert_not_called()
        await server._handle_request("changes/update", delta())
        task = asyncio.create_task(asyncio.sleep(30))
        server._tasks["task"], server._task_sessions["task"] = task, "session"
        try:
            with self.assertRaises(RpcError):
                await server._handle_request("session/delete", {"sessionId": "session"})
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        result = await server._handle_request("session/delete", {"sessionId": "session"})
        self.assertTrue(result["deleted"])
        self.assertNotIn("session", server.change_summaries.ready)

    async def test_prompt_reaches_main_and_inherited_subagent_without_entering_transcript(self):
        provider = mock.Mock()
        provider.chat_stream = mock.AsyncMock(return_value=ChatResult(content="done"))
        provider.consume_notice = lambda: None
        parent = Session("session")
        parent.review_summary = summary(3, "undone")
        child = Session("child")
        token = current_execution.set(ExecutionContext(session_id="session", review_summary=parent.review_summary))
        try:
            for session in (parent, child):
                await run_chat(session, "continue", ChatConfig(), provider, mock.AsyncMock())
                messages = provider.chat_stream.call_args.args[0]
                self.assertIn("用户已撤销", messages[0].content)
                self.assertIn("src/中文0.py", messages[0].content)
                self.assertFalse(any("本地文件审阅状态" in (m.content or "") for m in session.messages))
        finally:
            current_execution.reset(token)


if __name__ == "__main__":
    unittest.main()
