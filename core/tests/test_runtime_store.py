"""runtime-v1: intent before the effect boundary, unknown is not a failure."""

import os
import shutil
import tempfile
import unittest

from agent_core.agent.runtime_store import (
    KIND_COMMAND,
    KIND_FILE_EDIT,
    KIND_READ,
    RuntimeStore,
    RuntimeStoreError,
    SCHEMA_VERSION,
    STAGE_DISPATCHED,
    STAGE_SETTLED,
    TASK_ACTIVE,
    TASK_FINISHED,
    TASK_INTERRUPTED,
    UNKNOWN_STATE,
    kind_for_tool,
)


class StoreCase(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.mkdtemp(prefix="runtime-")
        self.store = RuntimeStore(self.directory, project_id="p1")

    def tearDown(self):
        shutil.rmtree(self.directory, ignore_errors=True)

    def _task(self, task_id="t1", session_id="s1"):
        self.store.begin_task(task_id, session_id, user_request="do the thing")
        return task_id


class TestSchema(StoreCase):

    def test_schema_version_is_recorded(self):
        self.assertEqual(self.store.schema_version(), SCHEMA_VERSION)
        self.assertTrue(os.path.exists(self.store.path))

    def test_reopening_keeps_the_records(self):
        self._task()
        reopened = RuntimeStore(self.directory, project_id="p1")
        self.assertEqual(reopened.task("t1")["state"], TASK_ACTIVE)


class TestTasks(StoreCase):

    def test_begin_task_persists_before_acceptance(self):
        self._task()
        task = self.store.task("t1")
        self.assertEqual(task["state"], TASK_ACTIVE)
        self.assertEqual(task["session_id"], "s1")
        self.assertEqual([item["task_id"] for item in self.store.active_tasks()], ["t1"])

    def test_finish_task_records_outcome_and_reason(self):
        self._task()
        self.store.finish_task("t1", "partial", "verification_failed")
        task = self.store.task("t1")
        self.assertEqual(task["state"], TASK_FINISHED)
        self.assertEqual(task["outcome"], "partial")
        self.assertEqual(task["stop_reason"], "verification_failed")
        self.assertEqual(self.store.active_tasks(), [])

    def test_restart_turns_active_tasks_into_interrupted(self):
        self._task("t1")
        recovered = self.store.recover_after_restart()
        self.assertEqual([item["task_id"] for item in recovered], ["t1"])
        self.assertEqual(self.store.task("t1")["state"], TASK_INTERRUPTED)
        self.assertEqual(self.store.active_tasks(), [])
        self.assertEqual([item["task_id"] for item in self.store.interrupted_tasks()], ["t1"])
        # A second restart has nothing left to recover.
        self.assertEqual(self.store.recover_after_restart(), [])

    def test_finished_tasks_are_not_touched_by_restart(self):
        self._task()
        self.store.finish_task("t1", "completed", "done")
        self.assertEqual(self.store.recover_after_restart(), [])
        self.assertEqual(self.store.task("t1")["state"], TASK_FINISHED)


class TestInvocations(StoreCase):

    def test_unsettled_intent_is_unresolved_even_before_dispatch(self):
        self._task()
        self.store.record_intent("i1", "t1", KIND_COMMAND, request_digest="h1")
        pending = self.store.unresolved_invocations("t1")
        self.assertEqual([item["invocation_id"] for item in pending], ["i1"])
        self.assertEqual(pending[0]["stage"], "intent")

    def test_dispatch_then_settle(self):
        self._task()
        self.store.record_intent("i1", "t1", KIND_FILE_EDIT)
        self.store.mark_dispatched("i1")
        self.assertEqual(self.store.invocation("i1")["stage"], STAGE_DISPATCHED)
        self.store.settle_invocation("i1", "succeeded", ["src/A.java"])
        settled = self.store.invocation("i1")
        self.assertEqual(settled["stage"], STAGE_SETTLED)
        self.assertEqual(settled["change_refs"], ["src/A.java"])
        self.assertEqual(self.store.unresolved_invocations("t1"), [])

    def test_unknown_stays_unresolved(self):
        self._task()
        self.store.record_intent("i1", "t1", KIND_COMMAND)
        self.store.settle_invocation("i1", UNKNOWN_STATE)
        self.assertEqual(len(self.store.unresolved_invocations("t1")), 1)
        self.assertEqual(self.store.counts()["unresolved"], 1)

    def test_illegal_terminal_state_is_refused(self):
        self._task()
        self.store.record_intent("i1", "t1", KIND_COMMAND)
        with self.assertRaises(RuntimeStoreError) as caught:
            self.store.settle_invocation("i1", "maybe")
        self.assertIn("非法调用终态", str(caught.exception))

    def test_pending_ids_are_scoped_to_the_task(self):
        self._task("t1")
        self._task("t2")
        self.store.record_intent("i1", "t1", KIND_COMMAND)
        self.store.record_intent("i2", "t2", KIND_COMMAND)
        self.assertEqual(self.store.pending_invocation_ids("t1"), ["i1"])

    def test_kind_is_derived_from_the_tool_name(self):
        self.assertEqual(kind_for_tool("run_command"), KIND_COMMAND)
        self.assertEqual(kind_for_tool("write_file"), KIND_FILE_EDIT)
        self.assertEqual(kind_for_tool("read_file"), KIND_READ)
        self.assertEqual(kind_for_tool("mcp__fs__read"), "mcp")


class TestSessionCleanup(StoreCase):

    def test_unresolved_rows_are_listed_per_session(self):
        self._task("t1", "s1")
        self.store.record_intent("i1", "t1", KIND_COMMAND)
        self.assertEqual(len(self.store.unresolved_for_session("s1")), 1)
        self.assertEqual(self.store.unresolved_for_session("s2"), [])

    def test_forget_session_drops_resolved_rows_only(self):
        self._task("t1", "s1")
        self._task("t2", "s1")
        self.store.record_intent("i1", "t1", KIND_FILE_EDIT)
        self.store.settle_invocation("i1", "succeeded")
        self.store.record_intent("i2", "t2", KIND_COMMAND)
        removed = self.store.forget_session("s1")
        self.assertEqual(removed, 1)
        self.assertIsNone(self.store.task("t1"))
        # "unknown" must not silently become "never happened".
        self.assertIsNotNone(self.store.task("t2"))
        self.assertEqual(len(self.store.unresolved_for_session("s1")), 1)

    def test_forget_unknown_session_is_a_no_op(self):
        self.assertEqual(self.store.forget_session("nope"), 0)
        self.assertEqual(self.store.forget_session(""), 0)


class TestCheckpoints(StoreCase):

    def test_latest_checkpoint_round_trips(self):
        self._task()
        self.store.save_checkpoint("t1", 1, user_request="first",
                                   constraints=["不要提交"], transcript={"step": 1},
                                   pending_invocations=["i1"])
        self.store.save_checkpoint("t1", 2, user_request="second")
        latest = self.store.latest_checkpoint("t1")
        self.assertEqual(latest["seq"], 2)
        self.assertEqual(latest["user_request"], "second")
        self.assertEqual(self.store.task("t1")["checkpoint_seq"], 2)
        first = self.store.latest_checkpoint("none")
        self.assertIsNone(first)

    def test_begin_task_writes_an_opening_checkpoint(self):
        self.store.begin_task("t9", "s1", user_request="hello")
        self.assertEqual(self.store.latest_checkpoint("t9")["user_request"], "hello")


class TestUsage(StoreCase):

    def test_reserved_usage_is_visible_and_estimated(self):
        self._task()
        self.store.reserve_request("r1", "t1", 100, 50)
        totals = self.store.usage_totals("t1")
        self.assertEqual(totals["reservedIn"], 100)
        self.assertTrue(totals["estimated"])
        self.assertEqual(totals["total"], 0)

    def test_settled_usage_reports_reported_totals(self):
        self._task()
        self.store.reserve_request("r1", "t1", 100, 50)
        self.store.settle_request("r1", 80, 20)
        totals = self.store.usage_totals("t1")
        self.assertEqual(totals["total"], 100)
        self.assertFalse(totals["estimated"])
        self.assertEqual(totals["reservedIn"], 0)

    def test_released_reservation_no_longer_holds_capacity(self):
        self._task()
        self.store.reserve_request("r1", "t1", 100, 50)
        self.store.release_request("r1")
        totals = self.store.usage_totals("t1")
        self.assertEqual(totals["reservedIn"], 0)
        self.assertFalse(totals["estimated"])

    def test_children_share_the_root_task_totals(self):
        self._task()
        self.store.reserve_request("r1", "t1", 10, 10, agent_id="sub-1")
        self.store.reserve_request("r2", "t1", 20, 20, agent_id="main")
        self.assertEqual(self.store.usage_totals("t1")["reservedIn"], 30)


class TestVerifications(StoreCase):

    def test_record_and_read_back(self):
        self._task()
        self.store.record_verification({
            "verificationId": "v1", "taskId": "t1", "profileId": "mvn",
            "label": "mvn test", "status": "passed", "exitCode": 0, "dirty": False,
        })
        stored = self.store.verification("v1")
        self.assertEqual(stored["status"], "passed")
        self.assertEqual(stored["exit_code"], 0)
        self.assertEqual([item["verification_id"] for item in self.store.verifications_for("t1")],
                         ["v1"])

    def test_invalidate_marks_only_passed_records(self):
        self._task()
        self.store.record_verification({"verificationId": "v1", "taskId": "t1", "status": "passed"})
        self.store.record_verification({"verificationId": "v2", "taskId": "t1", "status": "failed"})
        self.assertEqual(self.store.invalidate_verifications("source-changed", "t1"), 1)
        self.assertEqual(self.store.verification("v1")["status"], "stale")
        self.assertEqual(self.store.verification("v1")["invalidation"], "source-changed")
        self.assertEqual(self.store.verification("v2")["status"], "failed")


class TestHousekeeping(StoreCase):

    def test_counts_summarise_the_store(self):
        self._task()
        self.store.record_intent("i1", "t1", KIND_COMMAND)
        counts = self.store.counts()
        self.assertEqual(counts["tasks"], 1)
        self.assertEqual(counts["active"], 1)
        self.assertEqual(counts["unresolved"], 1)

    def test_prune_keeps_unresolved_attempts(self):
        self._task()
        self.store.record_intent("i1", "t1", KIND_COMMAND)
        self.store.prune()
        self.assertEqual(self.store.counts()["unresolved"], 1)

    def test_quota_is_not_hit_by_an_empty_store(self):
        self.store.ensure_capacity()


if __name__ == "__main__":
    unittest.main()
