"""Validate tool arguments before any handler runs.

A model that invents ``{"path": null}`` or passes ``NaN`` as a timeout should
get a precise, per-field error instead of an exception traceback from deep inside
a handler.  Validation is deliberately a small, dependency-free subset of JSON
Schema: type, enum, range, pattern, array bounds, required fields, plus a few
cross-field rules (a command is either ``argv`` or ``shell``, never both).

Nothing here echoes a raw value back to the model: errors carry the field path
and the reason only, so a mistyped secret never round-trips through the prompt.

Python 3.9 compatible.
"""

import math
import re
from typing import Any, Dict, Iterable, List, Optional

from agent_core.protocol import ErrorCode, ToolDef

INVALID_TOOL_ARGUMENTS = "INVALID_TOOL_ARGUMENTS"

# Hard ceilings on the argument tree, so a runaway payload cannot turn validation
# itself into the denial of service.
MAX_DEPTH = 6
MAX_ARRAY_ITEMS = 200
MAX_OBJECT_KEYS = 100
MAX_STRING_CHARS = 200_000

_TYPE_CHECKS = {
    "string": lambda v: isinstance(v, str),
    "integer": lambda v: isinstance(v, int) and not isinstance(v, bool),
    "number": lambda v: isinstance(v, (int, float)) and not isinstance(v, bool),
    "boolean": lambda v: isinstance(v, bool),
    "array": lambda v: isinstance(v, list),
    "object": lambda v: isinstance(v, dict),
    "null": lambda v: v is None,
}


def _error(path: str, code: str, message: str) -> Dict[str, str]:
    return {"path": path or "(root)", "code": code, "message": message}


def _validate_value(value: Any, schema: Dict[str, Any], path: str,
                    depth: int, errors: List[Dict[str, str]]) -> None:
    if depth > MAX_DEPTH:
        errors.append(_error(path, "too_deep", "参数嵌套超过上限"))
        return
    if not isinstance(schema, dict):
        return
    expected = schema.get("type")
    if isinstance(expected, list):
        if not any(_TYPE_CHECKS.get(item, lambda _v: True)(value) for item in expected):
            errors.append(_error(path, "type", "类型应为 %s" % "/".join(map(str, expected))))
            return
    elif isinstance(expected, str):
        check = _TYPE_CHECKS.get(expected)
        if check is not None and not check(value):
            errors.append(_error(path, "type", "类型应为 %s" % expected))
            return

    allowed = schema.get("enum")
    if isinstance(allowed, list) and value not in allowed:
        errors.append(_error(path, "enum", "取值不在允许范围"))
        return

    if isinstance(value, bool):
        return
    if isinstance(value, (int, float)):
        if isinstance(value, float) and not math.isfinite(value):
            errors.append(_error(path, "not_finite", "数值必须有限"))
            return
        minimum = schema.get("minimum")
        maximum = schema.get("maximum")
        try:
            if minimum is not None and value < float(minimum):
                errors.append(_error(path, "minimum", "小于最小值"))
            if maximum is not None and value > float(maximum):
                errors.append(_error(path, "maximum", "超过最大值"))
        except (TypeError, ValueError):
            pass
        return
    if isinstance(value, str):
        if len(value) > MAX_STRING_CHARS:
            errors.append(_error(path, "too_long", "字符串超过上限"))
            return
        pattern = schema.get("pattern")
        if isinstance(pattern, str) and pattern:
            try:
                if re.search(pattern, value) is None:
                    errors.append(_error(path, "pattern", "格式不匹配"))
            except re.error:
                pass
        return
    if isinstance(value, list):
        if len(value) > MAX_ARRAY_ITEMS or (
                isinstance(schema.get("maxItems"), int) and len(value) > int(schema["maxItems"])):
            errors.append(_error(path, "max_items", "数组元素超过上限"))
            return
        minimum_items = schema.get("minItems")
        if isinstance(minimum_items, int) and len(value) < minimum_items:
            errors.append(_error(path, "min_items", "数组元素少于下限"))
        items = schema.get("items")
        if isinstance(items, dict):
            for index, entry in enumerate(value):
                _validate_value(entry, items, "%s[%d]" % (path or "(root)", index),
                                depth + 1, errors)
        return
    if isinstance(value, dict):
        if len(value) > MAX_OBJECT_KEYS:
            errors.append(_error(path, "max_properties", "对象字段超过上限"))
            return
        properties = schema.get("properties") or {}
        for name in schema.get("required") or []:
            if name not in value:
                errors.append(_error(_join(path, name), "required", "缺少必填字段"))
        for name, child in value.items():
            child_schema = properties.get(name)
            if isinstance(child_schema, dict):
                _validate_value(child, child_schema, _join(path, name), depth + 1, errors)
        return


def _join(path: str, name: str) -> str:
    return name if not path else "%s.%s" % (path, name)


def _command_form_errors(arguments: Dict[str, Any]) -> List[Dict[str, str]]:
    """``run_command`` accepts exactly one form: structured argv or a shell line.

    A payload carrying both is ambiguous — the shell would have to guess which
    one was authorised — so it is rejected instead of silently preferring one.
    """
    mode = arguments.get("mode")
    has_argv = bool(str(arguments.get("executable") or "").strip()) or bool(arguments.get("args"))
    has_shell = bool(str(arguments.get("command") or "").strip())
    errors: List[Dict[str, str]] = []
    if mode not in (None, "", "argv", "shell"):
        errors.append(_error("mode", "enum", "mode 只能是 argv 或 shell"))
        return errors
    if mode == "argv":
        if not str(arguments.get("executable") or "").strip():
            errors.append(_error("executable", "required", "argv 模式需要 executable"))
        if has_shell:
            errors.append(_error("command", "exclusive", "argv 模式不能同时提供 command"))
        args = arguments.get("args")
        if args is not None and not isinstance(args, list):
            errors.append(_error("args", "type", "args 必须是字符串数组"))
        elif isinstance(args, list):
            if len(args) > 64:
                errors.append(_error("args", "max_items", "参数数量超过上限"))
            for index, item in enumerate(args):
                if not isinstance(item, str):
                    errors.append(_error("args[%d]" % index, "type", "参数必须是字符串"))
    elif mode == "shell":
        if not has_shell:
            errors.append(_error("command", "required", "shell 模式需要 command"))
        if has_argv:
            errors.append(_error("executable", "exclusive", "shell 模式不能同时提供 argv"))
    else:
        # Legacy payloads (no mode) keep working only in the shell form; an
        # executable without a mode is a caller bug, not a silent promotion.
        if has_argv and not has_shell:
            errors.append(_error("mode", "required", "argv 形式必须显式声明 mode=argv"))
    return errors


def validate_arguments(definition: ToolDef, arguments: Optional[Dict[str, Any]]) -> List[Dict[str, str]]:
    """Return a list of ``{path, code, message}``; empty means valid."""
    args = arguments if isinstance(arguments, dict) else {}
    errors: List[Dict[str, str]] = []
    if arguments is not None and not isinstance(arguments, dict):
        return [_error("(root)", "type", "工具参数必须是对象")]
    schema = definition.parameters if isinstance(definition.parameters, dict) else {}
    _validate_value(args, schema, "", 0, errors)
    if definition.name == "run_command" and not errors:
        errors.extend(_command_form_errors(args))
    return errors


class InvalidArguments(Exception):
    """Raised by callers that want the protocol-level error code."""

    def __init__(self, tool: str, errors: Iterable[Dict[str, str]]) -> None:
        self.tool = tool
        self.errors = list(errors)
        super().__init__(self.message())

    @property
    def code(self) -> str:
        return INVALID_TOOL_ARGUMENTS

    def message(self) -> str:
        parts = ["%s: %s" % (item["path"], item["message"]) for item in self.errors[:6]]
        return "工具参数无效（%s）: %s" % (self.tool, "; ".join(parts) or "未知字段")

    def payload(self) -> Dict[str, Any]:
        """Field paths only — never the offending values."""
        return {
            "code": INVALID_TOOL_ARGUMENTS,
            "tool": self.tool,
            "fields": [item["path"] for item in self.errors[:12]],
            "messages": [item["message"] for item in self.errors[:12]],
        }


__all__ = [
    "INVALID_TOOL_ARGUMENTS",
    "ErrorCode",
    "InvalidArguments",
    "validate_arguments",
]
