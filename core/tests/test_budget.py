"""Root budget: reserve before dispatch, settle once, never treat unknown as free."""

import asyncio
import unittest
from unittest import mock

import httpx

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
from agent_core.llm import transport as transport_module
from agent_core.llm.providers.openai_compat import OpenAICompatProvider
from agent_core.protocol import ChatConfig, ErrorCode, Message, Role, RpcError, ToolDef

URL = "http://host:8000/v1/chat/completions"
FALLBACK_URL = "http://tool-fallback.probe/v1/chat/completions"

# What an OpenAI-compatible endpoint actually sends: ``prompt_tokens`` /
# ``completion_tokens`` / ``total_tokens``, not our ``in``/``out`` keys.
USAGE_BODY = (
    'data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\n'
    'data: {"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":20,'
    '"total_tokens":120}}\n\n'
    'data: [DONE]\n\n'
)
PLAIN_BODY = (
    'data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\n'
    'data: [DONE]\n\n'
)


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


class TestPerDispatchReservation(unittest.TestCase):
    """R07: every request that leaves the process takes its own reservation.

    A single reservation taken before ``chat_stream`` hid retries: one 503 plus a
    successful retry used one hold, and a run that sent three requests looked
    like one.  These tests pin the per-attempt accounting and its three outcomes
    (settled, released, still uncertain).
    """

    def _config(self, url=URL):
        return ChatConfig(provider="openai_compat", model="glm-5.1",
                          base_url=url, max_tokens=64)

    def _run(self, provider, budget, tools=None, url=URL):
        async def noop(_token):
            return None

        async def scenario():
            return await BudgetedProvider(provider, budget, "t1").chat_stream(
                _messages(), tools=tools, config=self._config(url),
                on_token=noop, on_tool_call=noop)

        with mock.patch.object(transport_module, "BACKOFF_SEC", (0, 0)):
            return asyncio.run(scenario())

    def _states(self, budget):
        return [item.state for item in budget._reservations.values()]

    def test_a_retry_takes_its_own_hold_and_the_refused_one_is_freed(self):
        attempts = []

        def handler(request):
            attempts.append(1)
            if len(attempts) == 1:
                return httpx.Response(503, content=b'{"error":"overloaded"}')
            return httpx.Response(200, content=USAGE_BODY.encode("utf-8"))

        budget = RootBudget("t1", 100000)
        result = self._run(OpenAICompatProvider(transport=httpx.MockTransport(handler)),
                           budget)

        self.assertEqual(result.content, "ok")
        self.assertEqual(len(attempts), 2)
        self.assertEqual(self._states(budget).count(RELEASED), 1)
        self.assertEqual(self._states(budget).count(SETTLED), 1)
        # Only the delivered attempt is charged; the refused one cost nothing.
        self.assertEqual(budget.used_tokens(), 120)
        self.assertFalse(budget.payload()["estimated"])

    def test_exhausted_retries_leave_no_charge_behind(self):
        def handler(request):
            return httpx.Response(503, content=b'{"error":"overloaded"}')

        budget = RootBudget("t1", 100000)
        with self.assertRaises(RpcError):
            self._run(OpenAICompatProvider(transport=httpx.MockTransport(handler)), budget)

        self.assertEqual(self._states(budget).count(RELEASED), 3)
        self.assertEqual(budget.used_tokens(), 0)

    def test_a_delivered_attempt_without_usage_keeps_its_hold(self):
        def handler(request):
            return httpx.Response(200, content=PLAIN_BODY.encode("utf-8"))

        budget = RootBudget("t1", 100000)
        self._run(OpenAICompatProvider(transport=httpx.MockTransport(handler)), budget)

        self.assertEqual(self._states(budget), [RESERVED])
        self.assertTrue(budget.payload()["estimated"])

    def test_openai_usage_keys_are_normalized_before_settling(self):
        def handler(request):
            return httpx.Response(200, content=USAGE_BODY.encode("utf-8"))

        budget = RootBudget("t1", 100000)
        result = self._run(OpenAICompatProvider(transport=httpx.MockTransport(handler)),
                           budget)

        # Both Shells and the budget read in/out/total, never prompt_tokens.
        self.assertEqual(result.usage, {"in": 100, "out": 20, "total": 120})
        self.assertEqual(budget.used_tokens(), 120)

    def test_the_budget_gate_runs_before_anything_is_sent(self):
        attempts = []

        def handler(request):
            attempts.append(1)
            return httpx.Response(200, content=USAGE_BODY.encode("utf-8"))

        budget = RootBudget("t1", 1)
        with self.assertRaises(BudgetExhausted):
            self._run(OpenAICompatProvider(transport=httpx.MockTransport(handler)), budget)

        self.assertEqual(attempts, [])
        self.assertEqual(budget.used_tokens(), 0)

    def test_the_tool_fallback_is_billed_as_its_own_request(self):
        requests = []

        def handler(request):
            requests.append(1)
            if len(requests) == 1:
                return httpx.Response(400, content=b'{"error":"model does not support tools"}')
            return httpx.Response(200, content=USAGE_BODY.encode("utf-8"))

        tool = ToolDef(name="read_file", description="read", parameters={"type": "object"})
        budget = RootBudget("t1", 100000)
        result = self._run(OpenAICompatProvider(transport=httpx.MockTransport(handler)),
                           budget, tools=[tool], url=FALLBACK_URL)

        self.assertEqual(result.content, "ok")
        self.assertEqual(len(requests), 2)
        self.assertEqual(self._states(budget).count(RELEASED), 1)
        self.assertEqual(self._states(budget).count(SETTLED), 1)
        self.assertEqual(budget.used_tokens(), 120)


class TestDefinitelyUnsent(unittest.TestCase):

    def test_only_failures_that_never_reached_the_endpoint_are_free(self):
        for exc in (transport_module.RetryableStatus(429), httpx.ConnectError(""),
                    httpx.ConnectTimeout(""), httpx.PoolTimeout("")):
            self.assertTrue(transport_module.definitely_unsent(exc), repr(exc))

    def test_a_delivered_request_is_never_treated_as_free(self):
        # A read timeout may still have run the model, so its hold stays.
        for exc in (httpx.ReadTimeout(""), httpx.ReadError(""), RuntimeError("x")):
            self.assertFalse(transport_module.definitely_unsent(exc), repr(exc))


if __name__ == "__main__":
    unittest.main()
