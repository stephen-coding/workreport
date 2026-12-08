"""Protocol models and envelope helpers (JSON-RPC-style envelope over JSON Lines).

All wire messages are plain dicts; the dataclasses below are the typed views used
inside the Core. Python 3.9 compatible (no PEP 604 unions).
"""

import json
import time
import uuid
from enum import Enum
from typing import Any, Dict, List, Optional

from pydantic import BaseModel, Field

from agent_core import __version__


# ---------------------------------------------------------------------------
# Domain models
# ---------------------------------------------------------------------------

class Role(str, Enum):
    SYSTEM = "system"
    USER = "user"
    ASSISTANT = "assistant"
    TOOL = "tool"


class Permission(str, Enum):
    AUTO = "auto"
    PREVIEW = "preview"
    CONFIRM = "confirm"


class ToolEffect(str, Enum):
    READ_ONLY = "read_only"
    INTERACTIVE = "interactive"
    SIDE_EFFECT = "side_effect"


class ToolCall(BaseModel):
    id: str
    name: str
    arguments: Dict[str, Any] = Field(default_factory=dict)
    invocation_id: str = Field(default_factory=lambda: uuid.uuid4().hex, exclude=True)


class Message(BaseModel):
    role: Role
    content: Optional[str] = None
    tool_calls: Optional[List[ToolCall]] = None
    tool_call_id: Optional[str] = None
    name: Optional[str] = None


class ToolDef(BaseModel):
    name: str
    description: str
    parameters: Dict[str, Any] = Field(default_factory=dict)
    permission: Permission = Permission.AUTO
    timeout_sec: float = 30.0
    max_concurrency: int = 4
    remote: bool = True
    effect: ToolEffect = ToolEffect.SIDE_EFFECT


class ToolResult(BaseModel):
    tool_call_id: str
    ok: bool
    content: Optional[str] = None
    error: Optional[str] = None
    error_code: Optional[str] = None
    invocation_id: Optional[str] = None
    state: Optional[str] = None
    change_refs: List[str] = Field(default_factory=list)
    file_revision: Optional[str] = None


class ChatConfig(BaseModel):
    """Runtime configuration pushed by the IDE via ``settings/update``."""

    provider: str = "ollama"  # "ollama" | "openai_compat"
    base_url: str = "http://localhost:11434"
    api_key: Optional[str] = None
    model: str = "qwen2.5:7b"
    temperature: float = 0.2
    max_tokens: int = 4096
    max_iterations: int = 40
    context_window: int = 32000  # model window in tokens; 0 falls back to DEFAULT_BUDGET
    tool_concurrency: int = 4
    subagent_concurrency: int = 3
    embedding_model: str = "nomic-embed-text"
    response_language: str = "auto"
    ui_locale: str = "zh-CN"
    edit_review_mode: str = "after_apply"
    mcp_servers: List[Dict[str, Any]] = Field(default_factory=list)
    # Empty means "use agent_core.agent.commands.DEFAULT_ALLOWLIST"; the shells
    # send their own list when the user overrides it.
    # 留空时使用内置白名单；用户覆盖后由 Shell 下发完整列表。
    command_allowlist: List[str] = Field(default_factory=list)
    # ---- Agent team (multi-agent collaboration) --------------------------------
    # Empty means "no team": behaviour is byte-for-byte the single-agent path.
    # 空值 = 未启用团队，行为与单代理完全一致（D-B：默认关闭）。
    active_team: str = ""
    team_max_members: int = 4          # concurrent members per team dispatch
    team_turn_cap: int = 12            # phase budget for one team run (anti-spin)
    # D-A: once the pre-review checkpoint is approved, member writes/commands in
    # that implementation phase run without per-edit diff cards.
    team_auto_after_preapprove: bool = True
    # ---- 3.5-3.7 reliability knobs (both shells push the same keys) -------------
    # suggest: propose checks and ask; run_approved: only an approved workflow;
    # off: hand off with verification explicitly unverified.
    # 验证模式：suggest 建议并请求授权；run_approved 只跑已授权流程；off 明确标注未验证。
    verification_mode: str = "suggest"
    # Combined input/output tokens per root task; 0 disables the guard.
    # 根任务输入+输出 token 合计上限；0 表示不限制。
    root_token_budget: int = 100000
    # Eligible files per project; exceeding it reports partial coverage.
    # 单个项目参与索引的文件上限；超出时明确报告覆盖不完整。
    index_max_files: int = 50000
    # Host-approved check profiles: {profileId, executable, args, cwd, scope, ...}.
    # 宿主机批准的验证档案；项目文件不能自我批准。
    verification_profiles: List[Dict[str, Any]] = Field(default_factory=list)


class ContextSnapshot(BaseModel):
    """Context pushed by the IDE together with ``chat/start``."""

    project_root: Optional[str] = None
    current_file: Optional[str] = None
    selection: Optional[str] = None
    open_files: List[str] = Field(default_factory=list)


# ---------------------------------------------------------------------------
# Error codes
# ---------------------------------------------------------------------------

class ErrorCode:
    PROTOCOL_ERROR = "PROTOCOL_ERROR"
    INTERNAL_ERROR = "INTERNAL_ERROR"
    TOOL_NOT_FOUND = "TOOL_NOT_FOUND"
    TOOL_PERMISSION_DENIED = "TOOL_PERMISSION_DENIED"
    TOOL_TIMEOUT = "TOOL_TIMEOUT"
    TOOL_EXEC_ERROR = "TOOL_EXEC_ERROR"
    LLM_ERROR = "LLM_ERROR"
    CANCELLED = "CANCELLED"
    CONTEXT_OVERFLOW = "CONTEXT_OVERFLOW"
    RATE_LIMITED = "RATE_LIMITED"
    SESSION_BUSY = "SESSION_BUSY"
    DEFERRED_AFTER_ASK = "DEFERRED_AFTER_ASK"
    SKIPPED_AFTER_FAILURE = "SKIPPED_AFTER_FAILURE"
    # 3.5-3.7 additions: fail-closed codes the Shells render directly.
    # 3.5-3.7 新增：Shell 直接展示的失败关闭错误码。
    INVALID_TOOL_ARGUMENTS = "INVALID_TOOL_ARGUMENTS"
    RUNTIME_STORE_FAILED = "RUNTIME_STORE_FAILED"
    TRUST_REQUIRED = "TRUST_REQUIRED"
    NOT_AUTHORIZED = "NOT_AUTHORIZED"
    EVIDENCE_STALE = "EVIDENCE_STALE"
    USAGE_EXHAUSTED = "USAGE_EXHAUSTED"


class RpcError(Exception):
    """A protocol-level error carrying a stable error code."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


# ---------------------------------------------------------------------------
# Envelope helpers
# ---------------------------------------------------------------------------

def _now_ms() -> int:
    return int(time.time() * 1000)


def make_request(method: str, params: Optional[Dict[str, Any]] = None,
                 req_id: Optional[str] = None) -> Dict[str, Any]:
    return {
        "id": req_id or uuid.uuid4().hex,
        "method": method,
        "params": params or {},
        "ts": _now_ms(),
    }


def make_notification(method: str, params: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    return {
        "method": method,
        "params": params or {},
        "ts": _now_ms(),
    }


def make_response(req_id: str, result: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    return {"id": req_id, "ok": True, "result": result or {}}


def make_error(req_id: Optional[str], code: str, message: str) -> Dict[str, Any]:
    return {"id": req_id, "ok": False, "error": {"code": code, "message": message}}


def dumps(payload: Dict[str, Any]) -> str:
    """Serialize one envelope to a single JSON line (no raw newlines)."""
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


# Resolved once in agent_core/__init__.py so the CLI, the hello frame and the
# MCP clientInfo always report the same number.
# 版本号只在包初始化时解析一次，命令行、hello 帧与 MCP clientInfo 因此不会互相矛盾。
PROTOCOL_VERSION = "1.0"
CORE_VERSION = __version__
