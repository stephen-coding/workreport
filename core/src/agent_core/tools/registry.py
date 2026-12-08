"""Tool registry: definitions plus handlers.

Remote tools (``remote=True``) are executed by the IDE shell via ``tool/invoke``;
their handlers are attached by the remote proxy in M2. Built-in tools
(memory_*, skill_load ...) register plain async handlers.
"""

import logging
from typing import Awaitable, Callable, Dict, List, Optional

from agent_core.protocol import ToolCall, ToolDef, ToolEffect, ToolResult

LOGGER = logging.getLogger(__name__)

# 仅已知的内置只读工具可以并行；MCP 和自定义工具默认是副作用屏障。
READ_ONLY_TOOLS = frozenset({
    "read_file", "list_dir", "search_code", "git_log", "git_diff", "diagnostics",
    "memory_recall", "subagent_list", "team_list", "team_read", "code_search",
    "code_navigation",
})

ToolHandler = Callable[[ToolCall], Awaitable[ToolResult]]


class ToolRegistry:
    def __init__(self) -> None:
        self._defs: Dict[str, ToolDef] = {}
        self._handlers: Dict[str, ToolHandler] = {}

    def register(self, tool_def: ToolDef, handler: Optional[ToolHandler] = None) -> None:
        if "effect" not in tool_def.model_fields_set:
            if tool_def.name in READ_ONLY_TOOLS:
                tool_def = tool_def.model_copy(update={"effect": ToolEffect.READ_ONLY})
            elif tool_def.name == "ask_user":
                tool_def = tool_def.model_copy(update={"effect": ToolEffect.INTERACTIVE})
        if tool_def.name in self._defs:
            LOGGER.warning("tool %s re-registered", tool_def.name)
        self._defs[tool_def.name] = tool_def
        if handler is not None:
            self._handlers[tool_def.name] = handler

    def get(self, name: str) -> Optional[ToolDef]:
        return self._defs.get(name)

    def unregister(self, name: str) -> None:
        """Drop an optional tool (e.g. a capability the Shell did not advertise)."""
        self._defs.pop(name, None)
        self._handlers.pop(name, None)

    def handler(self, name: str) -> Optional[ToolHandler]:
        return self._handlers.get(name)

    def defs(self) -> List[ToolDef]:
        return list(self._defs.values())

    def names(self) -> List[str]:
        return sorted(self._defs.keys())
