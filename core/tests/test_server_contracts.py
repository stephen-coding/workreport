"""Server contracts: capability gating, trust gates and evidence bookkeeping."""

import asyncio
import shutil
import tempfile
import unittest

from agent_core.agent.budget import BudgetRegistry
from agent_core.agent.runtime_store import RuntimeStore, RuntimeStoreError
from agent_core.agent.trust import RESTRICTED, TRUSTED, TRUST_CAPABILITY, TrustService
from agent_core.agent.verification import VerificationProfile, VerificationService
from agent_core.agent.working_set import WorkingSetRegistry
from agent_core.protocol import ChatConfig, ErrorCode, ToolCall, ToolDef, ToolResult
from agent_core.rpc.server import (
    NAVIGATION_CAPABILITY,
    VERIFICATION_CAPABILITY,
    RpcServer,
)
from agent_core.tools.registry import ToolRegistry

PROFILE = {
    "profileId": "maven-test",
    "executable": "mvn",
    "args": ["-q", "test"],
    "scope": ["src/**"],
    "label": "Maven 单元测试",
}


class FakeGrants(object):
    def __init__(self, revoked=0):
        self.revoked = revoked
        self.calls = []

    def revoke_on_config_change(self, digest):
        self.calls.append(digest)
        return self.revoked

    def revoke_all(self):
        self.calls.append("all")


class FakeExecutions(object):
    def __init__(self, received=True):
        self.received = received
        self.invoked = 0
        self.pending = {}

    def result(self, params):
        return {"received": self.received}

    async def invoke(self, call, tool_def, payload):
        self.invoked += 1
        return ToolResult(tool_call_id=call.id, ok=True, content="ok")


class FakeIndex(object):
    def __init__(self):
        self.refreshed = 0

    def refresh_policy(self):
        self.refreshed += 1

    def policy(self):
        return self

    def summary(self):
        return {"rules": 0}


class FakeMCP(object):
    def __init__(self):
        self.refreshes = 0

    async def refresh(self, tools, settings):
        self.refreshes += 1


class ServerCase(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.mkdtemp(prefix="server-")
        self.server = self._server()

    def tearDown(self):
        shutil.rmtree(self.directory, ignore_errors=True)

    def _server(self, capabilities=(TRUST_CAPABILITY,), trusted=True, **config):
        server = object.__new__(RpcServer)
        server.project_root = None
        server.tools = ToolRegistry()
        server._shell_proxy = object()
        server._shell_capabilities = set(capabilities)
        server.trust = TrustService("D:/work/app")
        server.trust.apply({"state": TRUSTED if trusted else RESTRICTED, "epoch": 1})
        server.grants = FakeGrants()
        server.runtime = RuntimeStore(self.directory, project_id="p1")
        server.verifications = VerificationService(server.runtime)
        server.working = WorkingSetRegistry()
        server.budgets = BudgetRegistry()
        server.index = FakeIndex()
        server.config = ChatConfig(**config)
        server.notifications = []
        server._invocation_intents = {}
        server.executions = FakeExecutions()
        server._send_notification = lambda method, params=None: server.notifications.append(
            (method, params or {}))
        return server

    def events(self):
        return [method for method, _ in self.server.notifications]


class TestCapabilities(ServerCase):

    def test_navigation_tool_exists_only_when_the_shell_supports_it(self):
        self.server._shell_capabilities = {NAVIGATION_CAPABILITY}
        self.server._sync_navigation_tool()
        self.assertIsNotNone(self.server.tools.get("code_navigation"))
        self.server._shell_capabilities = set()
        self.server._sync_navigation_tool()
        self.assertIsNone(self.server.tools.get("code_navigation"))

    def test_a_shell_without_the_trust_contract_is_held_to_the_same_gate(self):
        # R02: a Shell that never sent ``workspace/trust`` cannot vouch for the
        # workspace, so it is treated as restricted instead of silently exempt.
        # 未声明信任合约的 Shell 不能代表工作区授信，按受限处理而不是豁免。
        server = self._server(capabilities=set(), trusted=False)
        self.assertFalse(server._trust_managed())
        self.assertIn("受限模式", server._index_block_reason())

    def test_restricted_managed_workspace_blocks_the_index(self):
        server = self._server(trusted=False)
        self.assertTrue(server._trust_managed())
        self.assertIn("受限模式", server._index_block_reason())

    def test_trusted_workspace_indexes_normally(self):
        self.assertIsNone(self.server._index_block_reason())


class TestMcpTrustGate(ServerCase):

    def _with_mcp(self, **kwargs):
        server = self._server(**kwargs)
        server.mcp = FakeMCP()
        server._mcp_settings = []
        return server

    def test_restricted_workspace_starts_no_mcp_server(self):
        server = self._with_mcp(trusted=False)
        asyncio.run(server._refresh_mcp())
        self.assertEqual(server.mcp.refreshes, 0)
        self.assertTrue(server._mcp_deferred)

    def test_trust_grant_starts_the_deferred_servers(self):
        server = self._with_mcp(trusted=False)

        async def scenario():
            await server._refresh_mcp()
            server._workspace_trust({"state": TRUSTED, "epoch": 2})
            await asyncio.sleep(0)

        asyncio.run(scenario())
        self.assertEqual(server.mcp.refreshes, 1)
        self.assertFalse(server._mcp_deferred)

    def test_a_shell_without_the_trust_contract_starts_no_mcp_server(self):
        # Same fail-closed rule as the index gate: no trust answer, no process.
        server = self._with_mcp(capabilities=set(), trusted=False)
        asyncio.run(server._refresh_mcp())
        self.assertEqual(server.mcp.refreshes, 0)
        self.assertTrue(server._mcp_deferred)


class TestInlineTrustGate(ServerCase):

    def _inline(self, server):
        sent = []
        server._send = sent.append
        asyncio.run(server._run_inline(1, {"prefix": "int x =", "suffix": ";",
                                           "language": "java", "maxTokens": 8}))
        return sent

    def test_a_shell_without_the_trust_contract_gets_no_completion(self):
        sent = self._inline(self._server(capabilities=set(), trusted=False))
        self.assertEqual(len(sent), 1)
        self.assertEqual("untrusted", sent[0]["result"].get("skipped"))
        self.assertEqual("", sent[0]["result"].get("text"))

    def test_a_restricted_managed_workspace_gets_no_completion(self):
        sent = self._inline(self._server(trusted=False))
        self.assertEqual("untrusted", sent[0]["result"].get("skipped"))


class TestProjectReadTrustGate(ServerCase):

    def _invoke(self, server, name="read_file"):
        async def handler(call):
            return ToolResult(tool_call_id=call.id, ok=True, content="secret")

        server.tools.register(ToolDef(name=name, description="read"), handler)
        return asyncio.run(server._invoke_shell_tool(
            ToolCall(id="c1", name=name, arguments={"path": "a.java"})))

    def test_a_shell_without_the_trust_contract_cannot_read_project_files(self):
        server = self._server(capabilities=set(), trusted=False)
        result = self._invoke(server)
        self.assertFalse(result.ok)
        self.assertEqual(ErrorCode.TRUST_REQUIRED, result.error_code)
        self.assertEqual(0, server.executions.invoked)

    def test_a_trusted_workspace_reads_project_files_normally(self):
        result = self._invoke(self.server)
        self.assertTrue(result.ok)
        self.assertEqual(1, self.server.executions.invoked)


class TestInvocationSettlement(ServerCase):
    """A normal result must settle the durable row it was announced for.

    Without this the intent written *before* the effect boundary stays
    unresolved forever, which makes every tool call look unproven and blocks
    deleting the conversation that owns it.
    """

    def _intent(self, invocation="inv1", task="t1", name="read_file"):
        self.server.runtime.begin_task(task, "s1", "读一个文件")
        self.server.runtime.record_intent(invocation, task, "read")
        self.server.runtime.mark_dispatched(invocation)
        self.server._invocation_intents[invocation] = {
            "taskId": task, "toolName": name, "startedAt": 0.0}

    def test_a_successful_result_settles_the_durable_row(self):
        self._intent()
        received = self.server._tool_result(
            {"invocationId": "inv1", "ok": True, "state": "succeeded",
             "changeRefs": ["c1"]})
        self.assertTrue(received["received"])
        stored = self.server.runtime.invocation("inv1")
        self.assertEqual("settled", stored["stage"])
        self.assertEqual("succeeded", stored["result_state"])
        self.assertEqual(["c1"], stored["change_refs"])
        self.assertEqual([], self.server.runtime.unresolved_for_session("s1"))

    def test_a_cancelled_result_keeps_its_own_state(self):
        self._intent()
        self.server._tool_result({"invocationId": "inv1", "ok": False, "state": "cancelled"})
        self.assertEqual("cancelled", self.server.runtime.invocation("inv1")["result_state"])
        self.assertEqual([], self.server.runtime.unresolved_for_session("s1"))

    def test_an_unknown_result_stays_unresolved(self):
        self._intent()
        self.server._tool_result({"invocationId": "inv1", "ok": False, "state": "unknown"})
        self.assertEqual("unknown", self.server.runtime.invocation("inv1")["result_state"])
        self.assertEqual(1, len(self.server.runtime.unresolved_for_session("s1")))

    def test_a_duplicate_result_settles_nothing(self):
        self._intent()
        self.server.executions = FakeExecutions(received=False)
        received = self.server._tool_result({"invocationId": "inv1", "ok": True})
        self.assertFalse(received["received"])
        self.assertEqual("dispatched", self.server.runtime.invocation("inv1")["stage"])

    def test_a_failed_settlement_keeps_the_row_unresolved(self):
        self._intent()
        durable = self.server.runtime

        class BrokenStore(object):
            def settle_invocation(self, *args, **kwargs):
                raise RuntimeStoreError("disk full")

        self.server.runtime = BrokenStore()
        received = self.server._tool_result({"invocationId": "inv1", "ok": True})
        # The caller still gets its result, but nothing claims it was recorded.
        self.assertTrue(received["received"])
        self.assertEqual(1, len(durable.unresolved_for_session("s1")))


class TestConfigDigest(ServerCase):

    def test_first_digest_only_records(self):
        self.assertEqual(self.server._refresh_config_digest(), 0)
        self.assertEqual(self.server.grants.calls, [])

    def test_changed_digest_revokes_grants_and_notifies(self):
        self.server._config_digest = "stale-digest"
        self.server.grants.revoked = 2
        self.assertEqual(self.server._refresh_config_digest(), 2)
        self.assertEqual(len(self.server.grants.calls), 1)
        self.assertIn("workspace/grantsRevoked", self.events())

    def test_unchanged_digest_revokes_nothing(self):
        self.server._refresh_config_digest()
        digest = self.server._config_digest
        self.server._config_digest = digest
        self.assertEqual(self.server._refresh_config_digest(), 0)
        self.assertEqual(self.server.grants.calls, [])


class TestEvidence(ServerCase):

    def _prose_result(self, **facts):
        return self.server._record_verification(
            dict({"ok": True}, **facts), {"taskId": "t1", "toolName": "run_command"}, "t1")

    def test_prose_is_not_evidence(self):
        self.assertIsNone(self._prose_result(verification=None))
        self.assertIsNone(self.server._record_verification(
            {"ok": True, "output": "所有测试通过"}, {"taskId": "t1"}, "t1"))

    def test_untrusted_workspace_creates_no_record(self):
        server = self._server(trusted=False)
        self.assertIsNone(server._record_verification(
            {"ok": True, "verification": {"profileId": "maven-test", "exitCode": 0}},
            {"taskId": "t1"}, "t1"))

    def test_verification_off_records_nothing(self):
        server = self._server(verification_mode="off")
        self.assertIsNone(server._record_verification(
            {"ok": True, "verification": {"profileId": "maven-test", "exitCode": 0}},
            {"taskId": "t1"}, "t1"))

    def test_approved_profile_with_zero_exit_is_passed(self):
        server = self._server(verification_profiles=[PROFILE])
        record = server._record_verification(
            {"ok": True, "verification": {"profileId": "maven-test", "exitCode": 0}},
            {"taskId": "t1", "startedAt": 1.0}, "t1")
        self.assertEqual(record["status"], "passed")
        self.assertEqual(server.verifications.status_for("t1"), "passed")
        self.assertIn("verification/recorded", [m for m, _ in server.notifications])

    def test_unapproved_profile_is_never_passed(self):
        record = self.server._record_verification(
            {"ok": True, "verification": {"profileId": "maven-test", "exitCode": 0}},
            {"taskId": "t1"}, "t1")
        self.assertEqual(record["status"], "inconclusive")
        self.assertEqual(record["invalidation"], "profile-not-approved")
        self.assertEqual(self.server.verifications.status_for("t1"), "inconclusive")

    def test_dirty_workspace_downgrades_a_passing_check(self):
        server = self._server(verification_profiles=[PROFILE])
        record = server._record_verification(
            {"ok": True, "verification": {"profileId": "maven-test", "exitCode": 0,
                                          "dirty": True}},
            {"taskId": "t1"}, "t1")
        self.assertEqual(record["status"], "inconclusive")
        self.assertEqual(record["invalidation"], "dirty-buffer")


class TestSettlement(ServerCase):

    def _seed_passed(self):
        profile = VerificationProfile.parse(PROFILE)
        self.server.verifications.record("t1", profile, 0)
        self.assertEqual(self.server.verifications.status_for("t1"), "passed")

    def test_a_successful_write_invalidates_earlier_evidence(self):
        self._seed_passed()
        self.server._settle_invocation({"ok": True}, {"taskId": "t1", "toolName": "write_file"})
        self.assertEqual(self.server.verifications.status_for("t1"), "stale")

    def test_a_failed_write_leaves_evidence_alone(self):
        self._seed_passed()
        self.server._settle_invocation({"ok": False}, {"taskId": "t1", "toolName": "edit_file"})
        self.assertEqual(self.server.verifications.status_for("t1"), "passed")

    def test_an_orphan_result_settles_nothing(self):
        self.server.executions = FakeExecutions(received=False)
        self.server._invocation_intents["i1"] = {"taskId": "t1", "toolName": "write_file"}
        result = self.server._tool_result({"invocationId": "i1", "ok": True})
        self.assertFalse(result["received"])
        # The intent survives: an orphan frame is not proof the call happened.
        self.assertIn("i1", self.server._invocation_intents)

    def test_a_received_result_settles_the_intent(self):
        self._seed_passed()
        self.server._invocation_intents["i1"] = {"taskId": "t1", "toolName": "write_file"}
        self.assertTrue(self.server._tool_result({"invocationId": "i1", "ok": True})["received"])
        self.assertNotIn("i1", self.server._invocation_intents)
        self.assertEqual(self.server.verifications.status_for("t1"), "stale")


class TestWorkspaceEvents(ServerCase):

    def test_ignore_rule_change_reloads_the_policy(self):
        self.server._workspace_events({"revision": 4, "paths": [".gitignore"]})
        self.assertEqual(self.server.index.refreshed, 1)
        self.assertIn("index/policyChanged", self.events())

    def test_any_change_makes_earlier_evidence_stale(self):
        self.server.verifications.record("t1", VerificationProfile.parse(PROFILE), 0)
        self.server._workspace_events({"revision": 5, "events": [{"path": "src/A.java"}]})
        self.assertEqual(self.server.verifications.status_for("t1"), "stale")
        self.assertEqual(self.server.index.refreshed, 0)


class TestHandoff(ServerCase):

    def test_skipped_checks_explain_themselves(self):
        card = self.server._handoff_card("t1", None, "none", [], {"total": 0})
        self.assertEqual(card["checks"], [])
        self.assertTrue(card["skippedChecks"])
        self.assertIn("没有已批准的验证档案", card["skippedChecks"][0]["reason"])
        self.assertEqual(card["usage"]["tokens"], 0)
        self.assertIn("measured", card["usage"])

    def test_checks_that_ran_are_listed_with_their_exit_code(self):
        self.server.verifications.record("t1", VerificationProfile.parse(PROFILE), 0,
                                         invocation_id="i1")
        card = self.server._handoff_card("t1", None, "kept", [], {"total": 42})
        self.assertEqual(len(card["checks"]), 1)
        check = card["checks"][0]
        self.assertEqual(check["profileId"], "maven-test")
        self.assertEqual(check["status"], "passed")
        self.assertEqual(check["exitCode"], 0)
        self.assertEqual(card["skippedChecks"], [])
        self.assertEqual(card["review"], "kept")


if __name__ == "__main__":
    unittest.main()
