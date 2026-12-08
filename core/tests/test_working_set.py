"""Deterministic working set: user constraints are pinned, model prose is not."""

import unittest

from agent_core.agent.working_set import (
    MAX_CONSTRAINTS,
    SOURCE_MODEL,
    SOURCE_USER,
    WorkingSet,
    WorkingSetRegistry,
)


class TestConstraints(unittest.TestCase):

    def test_only_user_constraints_are_pinned(self):
        working = WorkingSet(task_id="t1")
        working.add_constraint("不要改动 public API")
        working.add_constraint("我总结过：测试应该都通过", source=SOURCE_MODEL)
        self.assertEqual(working.pinned_constraints(), ["不要改动 public API"])
        # The advisory entry is still visible in the payload, just not pinned.
        self.assertEqual(len(working.payload()["constraints"]), 2)

    def test_duplicate_text_is_stored_once(self):
        working = WorkingSet()
        self.assertTrue(working.add_constraint("保留 Java 8 兼容"))
        self.assertFalse(working.add_constraint("  保留 Java 8   兼容 "))
        self.assertEqual(len(working.payload()["constraints"]), 1)

    def test_overflow_drops_advisory_entries_before_user_ones(self):
        working = WorkingSet()
        working.add_constraint("advisory", source=SOURCE_MODEL)
        for index in range(MAX_CONSTRAINTS):
            working.add_constraint("user-%d" % index)
        self.assertLessEqual(len(working.payload()["constraints"]), MAX_CONSTRAINTS)
        texts = working.pinned_constraints()
        self.assertTrue(all(text.startswith("user-") for text in texts))
        self.assertEqual(len(texts), MAX_CONSTRAINTS)

    def test_blank_text_is_ignored(self):
        working = WorkingSet()
        self.assertFalse(working.add_constraint("   "))
        self.assertEqual(working.payload()["constraints"], [])


class TestTaskBookkeeping(unittest.TestCase):

    def test_todos_track_active_items(self):
        working = WorkingSet()
        working.set_todos([
            {"id": "a", "content": "读代码", "status": "completed"},
            {"id": "b", "content": "改代码", "status": "pending"},
        ])
        self.assertEqual([todo["id"] for todo in working.active_todos()], ["b"])

    def test_changed_files_are_deduplicated(self):
        working = WorkingSet()
        working.note_change("src/A.java", origin="agent")
        working.note_change("src\\A.java", state="kept")
        changed = working.payload()["changedFiles"]
        self.assertEqual(len(changed), 1)
        self.assertEqual(changed[0]["path"], "src/A.java")
        self.assertEqual(changed[0]["state"], "kept")

    def test_evidence_ids_are_bounded_and_unique(self):
        working = WorkingSet()
        working.note_evidence(["e1", "e1", "e2"])
        self.assertEqual(working.payload()["evidenceIds"], ["e1", "e2"])

    def test_unresolved_can_be_named_and_resolved(self):
        working = WorkingSet()
        working.note_unresolved("inv-1", tool="run_command")
        working.note_unresolved("inv-1", tool="run_command", state="failed")
        self.assertEqual(len(working.payload()["unresolved"]), 1)
        self.assertEqual(working.payload()["unresolved"][0]["state"], "failed")
        self.assertTrue(working.resolve("inv-1"))
        self.assertFalse(working.resolve("inv-1"))


class TestRender(unittest.TestCase):

    def test_empty_working_set_renders_nothing(self):
        self.assertEqual(WorkingSet().render(), "")

    def test_render_marks_user_constraints_and_unknown_invocations(self):
        working = WorkingSet()
        working.add_constraint("不要提交")
        working.note_unresolved("inv-9", tool="run_command")
        text = working.render()
        self.assertIn("用户约束", text)
        self.assertIn("不要提交", text)
        self.assertIn("不得假定已执行", text)

    def test_render_is_capped(self):
        working = WorkingSet()
        for index in range(MAX_CONSTRAINTS):
            working.add_constraint("x" * 300 + str(index))
        self.assertLessEqual(len(working.render(limit_chars=200)), 200)


class TestRegistry(unittest.TestCase):

    def test_sets_are_per_task(self):
        registry = WorkingSetRegistry()
        first = registry.for_task("t1")
        first.add_constraint("只改测试")
        self.assertIsNone(registry.get("t2"))
        self.assertEqual(registry.for_task("t1").pinned_constraints(), ["只改测试"])
        registry.drop("t1")
        self.assertIsNone(registry.get("t1"))

    def test_snapshot_lists_every_task(self):
        registry = WorkingSetRegistry()
        registry.for_task("a").add_constraint("A")
        registry.for_task("b").add_constraint("B")
        self.assertEqual(set(registry.snapshot()), {"a", "b"})


if __name__ == "__main__":
    unittest.main()
