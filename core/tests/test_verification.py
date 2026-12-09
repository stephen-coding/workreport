"""Verification records: what was executed, on which inputs, with what status."""

import os
import re
import shutil
import tempfile
import unittest

from agent_core.agent.verification import (
    FAILED,
    INCONCLUSIVE,
    MODE_OFF,
    MODE_RUN_APPROVED,
    MODE_SUGGEST,
    PASSED,
    STALE,
    UNVERIFIED,
    VerificationProfile,
    VerificationService,
    command_digest,
    glob_to_regex,
    input_manifest,
)

PROFILE = {
    "profileId": "maven-test",
    "executable": "mvn",
    "args": ["-q", "test"],
    "scope": ["src/**"],
    "label": "Maven 单元测试",
}


class FakeStore(object):
    def __init__(self):
        self.records = []

    def record_verification(self, record):
        self.records.append(dict(record))

    def verifications_for(self, task_id):
        return [item for item in self.records if item.get("taskId") == task_id]

    def invalidate_verifications(self, reason, task_id=""):
        count = 0
        for record in self.records:
            if record.get("status") != PASSED:
                continue
            if task_id and record.get("taskId") != task_id:
                continue
            record["status"] = STALE
            record["invalidation"] = reason
            count += 1
        return count


class TestProfile(unittest.TestCase):

    def test_parse_requires_identity_and_executable(self):
        self.assertIsNone(VerificationProfile.parse({"args": ["test"]}))
        self.assertIsNone(VerificationProfile.parse({"profileId": "x"}))
        self.assertIsNone(VerificationProfile.parse("nonsense"))

    def test_parse_reads_host_approved_fields(self):
        profile = VerificationProfile.parse(PROFILE)
        self.assertEqual(profile.profile_id, "maven-test")
        self.assertEqual(profile.args, ["-q", "test"])
        self.assertEqual(profile.label, "Maven 单元测试")
        self.assertEqual(profile.display(), "mvn -q test")
        self.assertEqual(profile.timeout_sec, 300.0)

    def test_command_digest_tracks_the_command_not_the_label(self):
        first = VerificationProfile.parse(PROFILE)
        second = VerificationProfile.parse(dict(PROFILE, label="其他名字"))
        third = VerificationProfile.parse(dict(PROFILE, args=["test"]))
        self.assertEqual(command_digest(first), command_digest(second))
        self.assertNotEqual(command_digest(first), command_digest(third))

    def test_glob_translation_matches_project_paths(self):
        self.assertTrue(re.match(glob_to_regex("src/**"), "src/a/b.py"))
        self.assertFalse(re.match(glob_to_regex("src/**"), "tests/a.py"))


class TestRecord(unittest.TestCase):

    def setUp(self):
        self.store = FakeStore()
        self.service = VerificationService(self.store)
        self.profile = VerificationProfile.parse(PROFILE)

    def test_zero_exit_is_passed(self):
        record = self.service.record("t1", self.profile, 0)
        self.assertEqual(record["status"], PASSED)
        self.assertEqual(record["invalidation"], "")
        self.assertEqual(self.store.records[0]["verificationId"], record["verificationId"])

    def test_non_zero_exit_is_failed(self):
        self.assertEqual(self.service.record("t1", self.profile, 2)["status"], FAILED)

    def test_unknown_exit_is_inconclusive(self):
        self.assertEqual(self.service.record("t1", self.profile, None)["status"], INCONCLUSIVE)

    def test_dirty_buffer_downgrades_passed_to_inconclusive(self):
        record = self.service.record("t1", self.profile, 0, dirty=True)
        self.assertEqual(record["status"], INCONCLUSIVE)
        self.assertEqual(record["invalidation"], "dirty-buffer")

    def test_inputs_changed_during_the_check_is_stale(self):
        record = self.service.record("t1", self.profile, 0,
                                     manifest_before="aaaa", manifest_after="bbbb")
        self.assertEqual(record["status"], STALE)
        self.assertEqual(record["invalidation"], "inputs-changed-during-check")

    def test_unknown_status_falls_back_to_inconclusive(self):
        record = self.service.record("t1", self.profile, 0, status="probably-fine")
        self.assertEqual(record["status"], INCONCLUSIVE)


class TestStatusFor(unittest.TestCase):

    def setUp(self):
        self.store = FakeStore()
        self.service = VerificationService(self.store)
        self.profile = VerificationProfile.parse(PROFILE)

    def test_no_store_is_unverified(self):
        self.assertEqual(VerificationService().status_for("t1"), UNVERIFIED)

    def test_no_records_is_unverified(self):
        self.assertEqual(self.service.status_for("t1"), UNVERIFIED)

    def test_passing_record_wins_over_an_older_failure(self):
        self.service.record("t1", self.profile, 1)
        self.service.record("t1", self.profile, 0)
        self.assertEqual(self.service.status_for("t1"), PASSED)

    def test_failure_without_a_passing_run_is_failed(self):
        self.service.record("t1", self.profile, 1)
        self.assertEqual(self.service.status_for("t1"), FAILED)

    def test_records_of_other_tasks_do_not_leak(self):
        self.service.record("t2", self.profile, 0)
        self.assertEqual(self.service.status_for("t1"), UNVERIFIED)

    def test_invalidate_marks_only_passed_records_of_that_task(self):
        self.service.record("t1", self.profile, 0)
        self.service.record("t2", self.profile, 0)
        self.assertEqual(self.service.invalidate("source-changed", "t1"), 1)
        self.assertEqual(self.service.status_for("t1"), STALE)
        self.assertEqual(self.service.status_for("t2"), PASSED)
        self.assertEqual(self.store.records[0]["invalidation"], "source-changed")

    def test_invalidate_without_a_store_is_a_no_op(self):
        self.assertEqual(VerificationService().invalidate("source-changed"), 0)

    def test_a_real_failure_outranks_the_lost_pass(self):
        self.service.record("t1", self.profile, 0)
        self.service.record("t1", self.profile, 1)
        self.service.invalidate("source-changed", "t1")
        # The latest check still failed; invalidating the older pass does not
        # turn the task into a passing one.
        self.assertEqual(self.service.status_for("t1"), FAILED)

    def test_a_passing_profile_cannot_hide_a_failing_one(self):
        # ``unit`` green + ``integration`` red is a failed verification, not a
        # passed one: the two checks answer different questions.
        integration = VerificationProfile.parse(
            dict(PROFILE, profileId="integration", args=["verify"], label="集成测试"))
        self.service.record("t1", self.profile, 0)
        self.service.record("t1", integration, 1)
        self.assertEqual(self.service.status_for("t1"), FAILED)

    def test_a_rerun_replaces_the_profile_attempt_in_both_directions(self):
        integration = VerificationProfile.parse(
            dict(PROFILE, profileId="integration", args=["verify"], label="集成测试"))
        self.service.record("t1", self.profile, 0)
        self.service.record("t1", integration, 1)
        self.service.record("t1", integration, 0)
        # Only the current attempt per profile counts, so the rerun turns the
        # integration check green while ``unit`` stays green.
        self.assertEqual(self.service.status_for("t1"), PASSED)
        self.service.record("t1", self.profile, 2)
        self.assertEqual(self.service.status_for("t1"), FAILED)

    def test_a_stale_check_blocks_the_whole_task(self):
        integration = VerificationProfile.parse(
            dict(PROFILE, profileId="integration", args=["verify"], label="集成测试"))
        self.service.record("t1", self.profile, 0)
        self.service.record("t1", integration, 0)
        self.service.invalidate("source-changed", "t1")
        self.assertEqual(self.service.status_for("t1"), STALE)


class TestSuggest(unittest.TestCase):

    def setUp(self):
        self.service = VerificationService()
        self.profiles = VerificationService.profiles([PROFILE])

    def test_off_mode_allows_handoff_as_unverified(self):
        result = self.service.suggest(MODE_OFF, self.profiles)
        self.assertIsNone(result["suggestion"])
        self.assertEqual(result["verification"], UNVERIFIED)

    def test_without_approved_profiles_nothing_is_claimed(self):
        result = self.service.suggest(MODE_SUGGEST, {})
        self.assertIsNone(result["suggestion"])
        self.assertIn("没有已批准的验证档案", result["reason"])

    def test_approved_profile_is_offered_not_run(self):
        result = self.service.suggest(MODE_RUN_APPROVED, self.profiles)
        self.assertEqual(result["verification"], UNVERIFIED)
        self.assertEqual(result["suggestion"]["profileId"], "maven-test")
        self.assertIn("宿主批准", result["reason"])

    def test_unknown_mode_falls_back_to_suggest(self):
        self.assertEqual(VerificationService.mode("whatever"), MODE_SUGGEST)


class TestRepairBudget(unittest.TestCase):

    def test_two_repair_cycles_then_stop(self):
        self.assertTrue(VerificationService.repair_allowed(0, MODE_RUN_APPROVED, True))
        self.assertTrue(VerificationService.repair_allowed(1, MODE_RUN_APPROVED, True))
        self.assertFalse(VerificationService.repair_allowed(2, MODE_RUN_APPROVED, True))

    def test_no_repair_without_grant_or_with_verification_off(self):
        self.assertFalse(VerificationService.repair_allowed(0, MODE_RUN_APPROVED, False))
        self.assertFalse(VerificationService.repair_allowed(0, MODE_OFF, True))


class TestInputManifest(unittest.TestCase):

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="manifest-")

    def tearDown(self):
        shutil.rmtree(self.root, ignore_errors=True)

    def _write(self, relative, text):
        path = os.path.join(self.root, relative)
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
        return path

    def test_digest_is_stable_until_an_input_changes(self):
        self._write("src/A.java", "class A {}")
        first = input_manifest(self.root)
        self.assertTrue(first)
        self.assertEqual(first, input_manifest(self.root))
        self._write("src/A.java", "class A { int x; }")
        self.assertNotEqual(first, input_manifest(self.root))

    def test_scope_filters_the_inputs(self):
        self._write("src/A.java", "class A {}")
        self._write("docs/readme.md", "# docs")
        scoped = input_manifest(self.root, scope=["src/**"])
        unscoped = input_manifest(self.root)
        self.assertNotEqual(scoped, unscoped)

    def test_missing_root_has_no_digest(self):
        self.assertEqual(input_manifest(""), "")
        self.assertEqual(input_manifest(os.path.join(self.root, "nope")), "")


if __name__ == "__main__":
    unittest.main()
