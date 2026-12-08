"""Root budget: reserve before dispatch, settle once, never treat unknown as free."""

import asyncio
import unittest

from agent_core.agent.budget import (
    BudgetedProvider,
    BudgetExhausted,
    BudgetRegistry,
    DEFAULT_ROOT_BUDGET,
    RELEASED,
    RESERVED,
    RootBudget,
    SETTLED,
    WARN_RATIO,
)
from agent_core.protocol import ErrorCode, Message, Role


class Config(object):
    def __init__(self, max_tokens):
        self.max_tokens = max_tokens


class Result(object):
    def __init__(self, usage):
        self.usage = usage


class StubProvider(object):
    def __init__(self, usage=None, error=None):
        self.usage = usage
        self.error = error
        self.calls = 0

    async def chat_stream(self, messages, tools=None, config=None, on_token=None,
                          on_tool_call=None, on_reasoning=None):
        self.calls += 1
        if self.error is not None:
            raise self.error
        return Result(self.usage)


def _messages(text="hi"):
    return [Message(role=Role.USER, content=text)]


class TestRootBudget(unittest.TestCase):

    def test_reservation_holds_capacity_before_dispatch(self):
        budget = RootBudget("t1", 1000)
        self.assertEqual(budget.used_tokens(), 0)
        reservation = budget.reserve(100, 200)
        self.assertEqual(reservation.state, RESERVED)
        self.assertEqual(budget.used_tokens(), 300)
        self.assertEqual(budget.remaining(), 700)

    def test_settling_uses_reported_usage_and_only_once(self):
        budget = RootBudget("t1", 1000)
        reservation = budget.reserve(100, 200)
        budget.settle(reservation.request_id, 90, 40)
        self.assertEqual(budget.used_tokens(), 130)
        budget.settle(reservation.request_id, 900, 900)
        self.assertEqual(budget.used_tokens(), 130)
        self.assertEqual(reservation.state, SETTLED)

    def test_release_frees_the_hold_for_a_request_that_never_left(self):
        budget = RootBudget("t1", 1000)
        reservation = budget.reserve(100, 200)
        budget.release(reservation.request_id)
        self.assertEqual(budget.used_tokens(), 0)
        self.assertEqual(reservation.state, RELEASED)
        # A settled reservation is never silently released.
        second = budget.reserve(10, 10)
        budget.settle(second.request_id, 10, 5)
        budget.release(second.request_id)
        self.assertEqual(budget.used_tokens(), 15)

    def test_over_budget_reservation_is_refused_with_a_contract_code(self):
        budget = RootBudget("t1", 500)
        with self.assertRaises(BudgetExhausted) as caught:
            budget.reserve(400, 200)
        self.assertEqual(caught.exception.code, ErrorCode.USAGE_EXHAUSTED)
        self.assertEqual(budget.used_tokens(), 0)

    def test_zero_limit_means_unbounded(self):
        budget = RootBudget("t1", 0)
        budget.reserve(10 ** 6, 10 ** 6)
        self.assertFalse(budget.exhausted(10 ** 6, 10 ** 6))
        self.assertFalse(budget.warn())
        self.assertEqual(budget.remaining(), 0)

    def test_warning_fires_at_the_configured_ratio(self):
        budget = RootBudget("t1", 1000)
        budget.reserve(700, 0)
        self.assertFalse(budget.warn())
        budget.reserve(100, 0)
        self.assertTrue(budget.warn())
        self.assertGreaterEqual(budget.used_tokens(), int(1000 * WARN_RATIO))

    def test_payload_reports_uncertain_reservations(self):
        budget = RootBudget("t1", 1000)
        budget.reserve(100, 100)
        payload = budget.payload()
        self.assertTrue(payload["estimated"])
        self.assertEqual(len(payload["reservations"]), 1)
        self.assertEqual(payload["taskId"], "t1")


class TestBudgetRegistry(unittest.TestCase):

    def test_each_root_task_gets_one_budget(self):
        registry = BudgetRegistry(limit=2000)
        first = registry.budget_for("t1")
        self.assertIs(first, registry.budget_for("t1"))
        self.assertIsNot(first, registry.budget_for("t2"))
        self.assertEqual(first.limit, 2000)

    def test_default_limit_and_forget(self):
        registry = BudgetRegistry()
        self.assertEqual(registry.budget_for("t1").limit, DEFAULT_ROOT_BUDGET)
        registry.forget("t1")
        self.assertIsNone(registry.snapshot("t1"))

    def test_a_broken_store_factory_does_not_disable_the_budget(self):
        def broken():
            raise RuntimeError("store gone")

        budget = BudgetRegistry(store_factory=broken).budget_for("t1")
        budget.reserve(10, 10)
        self.assertEqual(budget.used_tokens(), 20)


class TestBudgetedProvider(unittest.TestCase):

    def _run(self, provider, budget):
        return asyncio.run(provider.chat_stream(_messages(), tools=[], config=Config(64),
                                                on_token=None, on_tool_call=None))

    def test_reported_usage_settles_the_reservation(self):
        budget = RootBudget("t1", 100000)
        stub = StubProvider({"in": 120, "out": 30})
        wrapped = BudgetedProvider(stub, budget, "t1", agent_id="sub-1")
        self._run(wrapped, budget)
        self.assertEqual(stub.calls, 1)
        self.assertEqual(budget.used_tokens(), 150)
        self.assertFalse(budget.payload()["estimated"])

    def test_missing_usage_stays_estimated_not_free(self):
        budget = RootBudget("t1", 100000)
        wrapped = BudgetedProvider(StubProvider(None), budget, "t1")
        self._run(wrapped, budget)
        self.assertGreater(budget.used_tokens(), 0)
        self.assertTrue(budget.payload()["estimated"])

    def test_children_bill_the_shared_root_budget(self):
        budget = RootBudget("root", 100000)
        main = BudgetedProvider(StubProvider({"in": 10, "out": 10}), budget, "root", "main")
        child = BudgetedProvider(StubProvider({"in": 20, "out": 20}), budget, "root", "sub-1")
        self._run(main, budget)
        self._run(child, budget)
        self.assertEqual(budget.used_tokens(), 60)

    def test_a_failed_attempt_keeps_its_reservation_visible(self):
        budget = RootBudget("t1", 100000)
        wrapped = BudgetedProvider(StubProvider(error=RuntimeError("stream died")),
                                   budget, "t1")
        with self.assertRaises(RuntimeError):
            self._run(wrapped, budget)
        # Delivery is uncertain, so the hold must not look like zero usage.
        self.assertGreater(budget.used_tokens(), 0)

    def test_attributes_fall_through_to_the_wrapped_provider(self):
        class Named(StubProvider):
            name = "vllm"

        wrapped = BudgetedProvider(Named(), RootBudget("t1", 1000), "t1")
        self.assertEqual(wrapped.name, "vllm")


if __name__ == "__main__":
    unittest.main()
