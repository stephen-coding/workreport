"""Token budget estimation, history trimming and complete request planning.

Counting is delegated to :mod:`agent_core.native`, which uses the Rust
tiktoken extension when it is importable and a cheap character heuristic
otherwise.
"""

import json
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence

from agent_core.native import BACKEND, count_tokens
from agent_core.protocol import ErrorCode, Message, RpcError, Role, ToolDef

DEFAULT_BUDGET = 24000  # conservative budget for 8k-32k window models
BUDGET_RATIO = 0.75      # keep 25% of the window for the reply and tool output
MIN_BUDGET = 4000
MAX_BUDGET = 200000

# Framing assumptions the endpoints add around the rendered content: one role
# marker plus separators per message, and a per-schema envelope for tools.
# 端点渲染时的结构性开销：每条消息的角色标记与分隔符，以及每个工具定义的封装。
MESSAGE_OVERHEAD = 4
TOOL_SCHEMA_OVERHEAD = 8
DEFAULT_WINDOW = 32000

# The BPE encoder costs more than linear time on a homogeneous string: 400k
# characters of one repeated letter took 126 s while holding the event loop, so a
# single pasted file froze every session. Above this length we encode a bounded
# prefix and extrapolate; the result is an estimate and is labelled as one.
# BPE 对同质长串是超线性的（40 万字符耗时 126 秒并阻塞事件循环），所以超长文本
# 只编码一个有界前缀再按比例外推，并把结果标记为“估算”。
LONG_TEXT = 20000
LONG_TEXT_SAMPLE = 8000


def budget_for(context_window: int) -> int:
    """History budget derived from the model's context window.

    A hardcoded 24000 wasted a 128k window and overflowed an 8k one. The clamp
    keeps a misconfigured value from starving the prompt or asking an endpoint
    for more than it can hold.
    预算随模型窗口缩放，并做上下限夹紧：写错配置也不会把提示词饿死或超出端点容量。
    """
    try:
        window = int(context_window or 0)
    except (TypeError, ValueError):
        return DEFAULT_BUDGET
    if window <= 0:
        return DEFAULT_BUDGET
    return max(MIN_BUDGET, min(int(window * BUDGET_RATIO), MAX_BUDGET))


def estimate_tokens(text: str) -> int:
    """Token count; long text is extrapolated from a bounded prefix."""
    text = text or ""
    if len(text) <= LONG_TEXT:
        return count_tokens(text)
    head = count_tokens(text[:LONG_TEXT_SAMPLE])
    if head <= 0:
        return 0
    scaled = int(round(head * (float(len(text)) / float(LONG_TEXT_SAMPLE))))
    return max(head, scaled)


def is_approximation(text: str) -> bool:
    """True when the count for this text is extrapolated rather than measured."""
    return len(text or "") > LONG_TEXT


def tokens_estimated() -> bool:
    """True when counts come from the heuristic, so the UI must label them."""
    return BACKEND != "rust"


def _message_tokens(message: Message) -> int:
    total = estimate_tokens(message.content or "")
    for call in message.tool_calls or []:
        total += estimate_tokens(call.name) + estimate_tokens(str(call.arguments))
    return total


def messages_tokens(messages: List[Message]) -> int:
    return sum(_message_tokens(message) for message in messages)


def tool_schema_tokens(tools: Optional[Sequence[ToolDef]]) -> int:
    """Cost of the schemas the provider actually renders for this request."""
    total = 0
    for tool in tools or []:
        total += TOOL_SCHEMA_OVERHEAD
        total += estimate_tokens(tool.name) + estimate_tokens(tool.description)
        try:
            rendered = json.dumps(tool.parameters or {}, ensure_ascii=False, sort_keys=True)
        except (TypeError, ValueError):
            rendered = str(tool.parameters or {})
        total += estimate_tokens(rendered)
    return total


def trim_history(messages: List[Message], budget: int = DEFAULT_BUDGET) -> List[Message]:
    """Keep the system prompt and drop the oldest rounds until in budget.

    Rounds go out whole: an assistant message that carries ``tool_calls`` is removed
    together with the tool results that follow it, otherwise the endpoint rejects the
    orphan ``tool`` message ("tool message must follow a tool_calls message").
    按“轮”从最旧丢：带 tool_calls 的 assistant 消息要和后面的 tool 结果一起丢，
    否则会留下孤立的 tool 消息，OpenAI 兼容端点会直接 400。

    Stale history goes first and the user's own prompt always survives, because vLLM
    answers 400 ``No user query found in messages.`` to a request without any
    ``user`` role. That 400 used to hit long tasks once the opening prompt was
    trimmed away.
    先丢历史、再丢本轮的工具轮，但用户提问本身永不丢弃——整段请求没有 user 角色时
    vLLM 会回 400 ``No user query found in messages.``，长任务里开头的提问被丢就会踩到。

    Token counts are computed once per message and then only subtracted. Recounting
    the whole history after every dropped round made a long conversation quadratic:
    150 tool rounds took 40 s inside the event loop, which froze every session (and
    made changing the model look useless because ``chat/start`` never ran).
    每条消息只分词一次，之后只做减法和前缀跳过：历史上每丢一轮就重算全量的话，
    150 轮要 40 秒且同步阻塞事件循环，表现为“聊久了换什么模型都卡死”。
    """
    system = [m for m in messages if m.role.value == "system"]
    rest = [m for m in messages if m.role.value != "system"]
    counts = [_message_tokens(message) for message in rest]
    total = sum(_message_tokens(message) for message in system) + sum(counts)
    if total <= budget:
        return list(messages)

    removed = [False] * len(rest)
    cut = 0

    # Pass 1: drop whole old turns (prompt + answers), keeping the newest turn.
    if rest and rest[0].role.value == "user":
        turn_starts = [i for i, m in enumerate(rest) if m.role.value == "user"]
        kept_turns = 0
        while total > budget and len(turn_starts) - kept_turns >= 2:
            next_start = turn_starts[kept_turns + 1]
            for i in range(cut, next_start):
                removed[i] = True
                total -= counts[i]
            cut = next_start
            kept_turns += 1

    # Pass 2: inside the surviving turn drop the oldest tool round, never a prompt.
    index = cut
    while total > budget and index < len(rest):
        if removed[index] or rest[index].role.value == "user":
            index += 1
            continue
        end = index + 1
        if rest[index].tool_calls:
            while end < len(rest) and rest[end].role.value == "tool":
                end += 1
        for i in range(index, end):
            removed[i] = True
            total -= counts[i]
        index = end

    kept = [m for i, m in enumerate(rest) if not removed[i]]
    # Never start with tool results whose assistant message was trimmed away.
    # 不要以孤立的 tool 结果开头。
    while kept and kept[0].role.value == "tool":
        kept.pop(0)
    return system + kept


# ---------------------------------------------------------------------------
# Complete request planning (3.6 design, §5.5)
# ---------------------------------------------------------------------------

@dataclass
class RequestPlan:
    """One validated request: instructions, schemas, status, history and evidence."""

    messages: List[Message] = field(default_factory=list)
    window: int = DEFAULT_WINDOW
    output_reserve: int = 0
    safety_reserve: int = 0
    input_tokens: int = 0
    history_budget: int = 0
    estimated: bool = True
    dropped_evidence: List[str] = field(default_factory=list)
    dropped_history: int = 0
    evidence_count: int = 0
    evidence_tokens: int = 0

    def payload(self) -> Dict[str, Any]:
        return {
            "window": self.window,
            "outputReserve": self.output_reserve,
            "safetyReserve": self.safety_reserve,
            "inputTokens": self.input_tokens,
            "historyBudget": self.history_budget,
            "estimated": self.estimated,
            "droppedEvidence": list(self.dropped_evidence),
            "droppedHistory": self.dropped_history,
            "evidenceCount": self.evidence_count,
            "evidenceTokens": self.evidence_tokens,
            "messageCount": len(self.messages),
        }


class ContextOverflow(RpcError):
    """Pinned material cannot fit: fail before the provider is called.

    ``CONTEXT_OVERFLOW``/``context_exhausted`` is deliberate. Dropping a user
    constraint or knowingly sending an oversized request is worse than stopping.
    """

    def __init__(self, message: str, required: int = 0, available: int = 0) -> None:
        super().__init__(ErrorCode.CONTEXT_OVERFLOW, message)
        self.required = int(required)
        self.available = int(available)

    def payload(self) -> Dict[str, Any]:
        return {"required": self.required, "available": self.available,
                "stopReason": "context_exhausted"}


def output_reserve_for(window: int, max_tokens: int = 0) -> int:
    """``min(configured max_tokens, floor(window / 4))``; larger only if it fits."""
    quarter = max(1, int(window) // 4)
    try:
        configured = int(max_tokens or 0)
    except (TypeError, ValueError):
        configured = 0
    if configured > 0:
        return max(1, min(configured, quarter))
    return quarter


def safety_reserve_for(window: int) -> int:
    """``max(256, ceil(window * 0.05))`` without float rounding surprises."""
    window = max(0, int(window))
    return max(256, (window * 5 + 99) // 100)


def plan_request(
    system_prompt: str,
    history: List[Message],
    tools: Optional[Sequence[ToolDef]] = None,
    context_window: int = 0,
    max_tokens: int = 0,
    evidence: Optional[List[Dict[str, str]]] = None,
    status: str = "",
    pinned: str = "",
) -> RequestPlan:
    """Fit one complete request into the window, deterministically.

    ``instructions + schemas + status + history + selected evidence +
    output reserve + safety reserve <= window``.

    Pinned material (instructions, explicit user constraints, required schemas,
    the status line) is never dropped. Optional evidence goes first, then the
    oldest complete rounds; if what remains still cannot fit, the caller gets
    :class:`ContextOverflow` before any provider request is made.
    """
    try:
        window = int(context_window or 0)
    except (TypeError, ValueError):
        window = 0
    if window <= 0:
        window = DEFAULT_WINDOW
    output_reserve = output_reserve_for(window, max_tokens)
    safety_reserve = safety_reserve_for(window)
    available = window - output_reserve - safety_reserve
    if available <= 0:
        raise ContextOverflow("上下文窗口不足以容纳输出预留，请调小 max_tokens 或换用更大窗口的模型。",
                              required=output_reserve + safety_reserve, available=window)

    prefix = system_prompt or ""
    if pinned:
        prefix += "\n\n任务工作集（确定性事实，不是新的权限）：\n" + pinned
    fixed = estimate_tokens(prefix) + MESSAGE_OVERHEAD + tool_schema_tokens(tools)
    if status:
        fixed += estimate_tokens(status) + MESSAGE_OVERHEAD
    if fixed > available:
        raise ContextOverflow(
            "指令、工具定义与状态栏已超出上下文预算，请精简自定义提示词或减少工具。",
            required=fixed, available=available)

    plan = RequestPlan(window=window, output_reserve=output_reserve,
                       safety_reserve=safety_reserve, estimated=tokens_estimated())
    if not plan.estimated and (is_approximation(prefix)
                               or any(is_approximation(m.content) for m in history)):
        plan.estimated = True

    # Optional evidence: keep the highest-ranked prefix, drop the tail.
    selected: List[str] = []
    evidence_tokens = 0
    for item in evidence or []:
        block = "\n\n---\n" + str(item.get("header") or "") + "\n" + str(item.get("text") or "")
        cost = estimate_tokens(block)
        if fixed + evidence_tokens + cost > available:
            plan.dropped_evidence.append(str(item.get("evidenceId") or "") or "unknown")
            continue
        selected.append(block)
        evidence_tokens += cost
        plan.evidence_count += 1
    plan.evidence_tokens = evidence_tokens

    # Per-message framing is part of the cost: budgeting history without it let a
    # "fitting" history overflow by MESSAGE_OVERHEAD × messages.
    # 每条消息的封装开销也要计入：否则“刚好装下”的历史会因逐条开销而超出。
    history_budget = available - fixed - evidence_tokens - MESSAGE_OVERHEAD * len(history)
    trimmed = trim_history(list(history), max(0, history_budget))
    plan.dropped_history = max(0, len(history) - len(trimmed))
    if not trimmed and history:
        raise ContextOverflow("历史消息无法在预算内容纳，请开启新会话或调高窗口。",
                              required=fixed, available=available)

    plan.input_tokens = (fixed + evidence_tokens
                         + messages_tokens(trimmed)
                         + MESSAGE_OVERHEAD * len(trimmed))
    if plan.input_tokens + output_reserve > window - safety_reserve:
        # Fail closed rather than submitting an oversized request.
        raise ContextOverflow("请求超出上下文窗口，已停止本次调用而未发送。",
                              required=plan.input_tokens + output_reserve,
                              available=window - safety_reserve)

    messages = [Message(role=Role.SYSTEM, content=prefix + "".join(selected))]
    messages.extend(trimmed)
    if status:
        messages.append(Message(role=Role.USER, content=status))
    plan.messages = messages
    plan.history_budget = history_budget
    return plan


__all__ = [
    "BUDGET_RATIO", "ContextOverflow", "DEFAULT_BUDGET", "DEFAULT_WINDOW",
    "MESSAGE_OVERHEAD", "MIN_BUDGET", "MAX_BUDGET", "LONG_TEXT",
    "LONG_TEXT_SAMPLE", "RequestPlan",
    "TOOL_SCHEMA_OVERHEAD", "budget_for", "estimate_tokens", "is_approximation",
    "messages_tokens",
    "output_reserve_for", "plan_request", "safety_reserve_for",
    "tokens_estimated", "tool_schema_tokens", "trim_history",
]
