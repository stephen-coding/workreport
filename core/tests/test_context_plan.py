"""Complete request planning: the total-budget invariant, honestly enforced."""

import unittest

from agent_core.llm.context import (
    ContextOverflow,
    DEFAULT_WINDOW,
    LONG_TEXT,
    MESSAGE_OVERHEAD,
    estimate_tokens,
    is_approximation,
    messages_tokens,
    output_reserve_for,
    plan_request,
    safety_reserve_for,
    tool_schema_tokens,
)
from agent_core.protocol import ChatConfig, ErrorCode, Message, Role


def _user(text):
    return Message(role=Role.USER, content=text)


def _assistant(text):
    return Message(role=Role.ASSISTANT, content=text)


class FakeTool(object):
    def __init__(self, name, description, parameters=None):
        self.name = name
        self.description = description
        self.parameters = parameters or {"type": "object", "properties": {}}


class TestReserves(unittest.TestCase):

    def test_output_reserve_is_min_of_configured_and_quarter(self):
        self.assertEqual(output_reserve_for(32000, 4096), 4096)
        self.assertEqual(output_reserve_for(32000, 100000), 8000)
        self.assertEqual(output_reserve_for(8000, 0), 2000)

    def test_safety_reserve_floor_and_ratio(self):
        self.assertEqual(safety_reserve_for(1000), 256)
        self.assertEqual(safety_reserve_for(32000), 1600)
        self.assertEqual(safety_reserve_for(0), 256)


class TestPlanRequest(unittest.TestCase):

    def test_plan_satisfies_the_total_budget(self):
        history = [_user("hi"), _assistant("hello"), _user("again")]
        plan = plan_request("system", history, context_window=8000, max_tokens=1024,
                            status="进度：1/3")
        self.assertLessEqual(plan.input_tokens + plan.output_reserve,
                             plan.window - plan.safety_reserve)
        self.assertEqual(plan.window, 8000)
        self.assertEqual(plan.output_reserve, 1024)
        self.assertEqual(plan.safety_reserve, 400)

    def test_status_is_appended_after_history_as_the_last_message(self):
        history = [_user("hi")]
        plan = plan_request("system", history, context_window=8000, max_tokens=512,
                            status="工具结果：ok")
        self.assertEqual(plan.messages[-1].role, Role.USER)
        self.assertIn("工具结果", plan.messages[-1].content)
        self.assertEqual(plan.messages[0].role, Role.SYSTEM)

    def test_pinned_working_set_rides_with_the_system_prompt(self):
        plan = plan_request("system", [_user("hi")], context_window=8000, max_tokens=512,
                            pinned="用户约束：不要提交")
        self.assertIn("不要提交", plan.messages[0].content)
        self.assertIn("不是新的权限", plan.messages[0].content)

    def test_evidence_overflow_drops_the_tail_and_reports_it(self):
        # Highest-ranked evidence is kept; whatever no longer fits is named.
        evidence = [
            {"evidenceId": "ev-1", "header": "a.py", "text": "def f(): pass"},
            {"evidenceId": "ev-2", "header": "b.py", "text": "y" * 400000},
        ]
        plan = plan_request("system", [_user("hi")], context_window=4000, max_tokens=256,
                            evidence=evidence)
        self.assertEqual(plan.dropped_evidence, ["ev-2"])
        self.assertEqual(plan.evidence_count, 1)
        self.assertIn("def f(): pass", plan.messages[0].content)
        self.assertIn("droppedEvidence", plan.payload())

    def test_small_evidence_fits_and_is_counted(self):
        evidence = [{"evidenceId": "ev-1", "header": "a.py", "text": "def f(): pass"}]
        plan = plan_request("system", [_user("hi")], context_window=8000, max_tokens=256,
                            evidence=evidence)
        self.assertEqual(plan.evidence_count, 1)
        self.assertEqual(plan.dropped_evidence, [])
        self.assertIn("def f(): pass", plan.messages[0].content)

    def test_too_small_window_fails_closed(self):
        with self.assertRaises(ContextOverflow) as caught:
            plan_request("system", [_user("hi")], context_window=300, max_tokens=256)
        self.assertEqual(caught.exception.code, ErrorCode.CONTEXT_OVERFLOW)
        payload = caught.exception.payload()
        self.assertEqual(payload["stopReason"], "context_exhausted")
        self.assertGreater(payload["required"], 0)

    def test_oversized_instructions_fail_before_any_request(self):
        with self.assertRaises(ContextOverflow):
            plan_request("x" * 400000, [_user("hi")], context_window=8000, max_tokens=256)

    def test_history_is_trimmed_and_reported(self):
        history = []
        for index in range(40):
            history.append(_user("question %d %s" % (index, "q" * 400)))
            history.append(_assistant("answer %d %s" % (index, "a" * 400)))
        plan = plan_request("system", history, context_window=6000, max_tokens=512)
        self.assertGreater(plan.dropped_history, 0)
        self.assertTrue(plan.messages)
        self.assertLessEqual(plan.input_tokens + plan.output_reserve,
                             plan.window - plan.safety_reserve)

    def test_tool_schemas_reduce_the_history_budget(self):
        tools = [FakeTool("tool_%d" % index, "describe %d" % index,
                          {"type": "object", "properties": {"p": {"type": "string"}}})
                 for index in range(20)]
        plain = plan_request("system", [_user("hi")], context_window=8000, max_tokens=256)
        with_tools = plan_request("system", [_user("hi")], tools=tools,
                                  context_window=8000, max_tokens=256)
        self.assertGreater(tool_schema_tokens(tools), 0)
        self.assertLess(with_tools.history_budget, plain.history_budget)

    def test_default_window_is_used_when_unset(self):
        plan = plan_request("system", [_user("hi")], context_window=0, max_tokens=256)
        self.assertEqual(plan.window, DEFAULT_WINDOW)

    def test_input_tokens_cover_every_message(self):
        history = [_user("hi"), _assistant("hello")]
        plan = plan_request("system", history, context_window=8000, max_tokens=256,
                            status="status")
        trimmed = plan.messages[1:]
        expected = messages_tokens(trimmed) + MESSAGE_OVERHEAD * len(trimmed)
        self.assertGreaterEqual(plan.input_tokens, expected)
        self.assertGreaterEqual(plan.input_tokens, estimate_tokens("system"))


class TestLongText(unittest.TestCase):

    def test_long_text_scales_without_measuring_it_all(self):
        import time

        short = estimate_tokens("z" * LONG_TEXT)
        started = time.time()
        long = estimate_tokens("z" * (LONG_TEXT * 10))
        elapsed = time.time() - started
        self.assertLess(elapsed, 5.0)
        self.assertGreater(long, short)
        # Extrapolation keeps the character-to-token ratio in the same order.
        self.assertGreater(long / float(short), 5.0)
        self.assertLess(long / float(short), 20.0)

    def test_approximation_flag_marks_what_is_extrapolated(self):
        self.assertFalse(is_approximation("short"))
        self.assertTrue(is_approximation("z" * (LONG_TEXT + 1)))

    def test_plan_reports_estimated_for_overlong_history(self):
        plan = plan_request("system", [_user("q" * (LONG_TEXT + 1))],
                            context_window=32000, max_tokens=256)
        self.assertTrue(plan.estimated)


class TestChatConfigDefaults(unittest.TestCase):

    def test_new_37_settings_have_defaults(self):
        config = ChatConfig()
        self.assertEqual(config.verification_mode, "suggest")
        self.assertEqual(config.root_token_budget, 100000)
        self.assertGreater(config.index_max_files, 0)


if __name__ == "__main__":
    unittest.main()
