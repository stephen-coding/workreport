"""JSON-RPC 2.0 server over stdio (JSON Lines).

Reads frames from stdin on a dedicated thread and dispatches them inside the
asyncio event loop; writes frames back to stdout. All logging goes to stderr so
stdout stays a clean protocol channel.
"""

import asyncio
import contextvars
import json
import logging
import os
import sys
import threading
import time
import uuid
from typing import Any, Dict, List, Optional

from agent_core.agent import ask as ask_tools
from agent_core.agent import subagent as subagent_tools
from agent_core.agent import team as team_tools
from agent_core.agent import todos as todo_tools
from agent_core import diagnostics
from agent_core.agent.budget import BudgetExhausted, BudgetRegistry, BudgetedProvider
from agent_core.agent.execution import ExecutionContext, current_execution, waiting
from agent_core.agent.change_summary import REVIEW_CAPABILITY, has_pending, number
from agent_core.agent.loop import SYSTEM_PROMPT, run_chat
from agent_core.agent.policy import (
    ARGV,
    AUTO,
    DENY,
    GrantStore,
    CommandRequest,
    PolicyEngine,
    config_digest,
)
from agent_core.agent.runtime_store import (
    SETTLED_STATES,
    UNKNOWN_STATE,
    RuntimeStore,
    RuntimeStoreError,
    kind_for_tool,
)
from agent_core.agent.search import SessionSearch
from agent_core.agent.session import Session, SessionManager, make_title
from agent_core.agent.store import SessionStore
from agent_core.agent.subagent import SubagentLoader, SubagentService
from agent_core.agent.task_state import Outcome, StopReason, TerminalState, outcome_for
from agent_core.agent.team import TeamLoader, TeamService
from agent_core.agent.trust import TRUST_CAPABILITY, TrustService
from agent_core.agent.verification import (
    VerificationProfile,
    VerificationService,
    input_manifest,
)
from agent_core.agent.working_set import WorkingSetRegistry
from agent_core.codeindex import CodeIndexService
from agent_core.llm import build_provider
from agent_core.llm.completion import complete as complete_inline
from agent_core.llm.context import tokens_estimated
from agent_core.mcp import MCPManager, parse_servers
from agent_core.memory import MemoryService
from agent_core.native import native_info
from agent_core.protocol import (
    CORE_VERSION,
    PROTOCOL_VERSION,
    ChatConfig,
    ContextSnapshot,
    ErrorCode,
    Permission,
    RpcError,
    ToolCall,
    ToolResult,
    dumps,
    make_error,
    make_notification,
    make_response,
)
from agent_core.rpc.recovery import RECONCILE_CAPABILITY, Reconciler, RecoveryService
from agent_core.rpc.tool_execution import LIFECYCLE_CAPABILITY, RemoteExecutions
from agent_core.rpc.change_review import ChangeSummaries
from agent_core.skills import SkillLoader, SkillService
from agent_core.tools.registry import ToolRegistry
from agent_core.tools.remote import NAVIGATION_TOOL, SHELL_TOOLS, RemoteToolProxy
from agent_core.tools.validation import validate_arguments
from agent_core.usage import UsageLog, default_log_dir

LOGGER = logging.getLogger(__name__)

HEARTBEAT_SECONDS = 3.0
CONFIRM_TIMEOUT = 1800.0
# A question to the user has no short deadline: people walk away. chat/cancel still
# interrupts the wait, and the Shell gets ask/withdraw so the card does not linger.
# 提问不设短超时：人会离开。需要中断时走 chat/cancel，卡片会收到 ask/withdraw 收起。
ASK_TIMEOUT = 1800.0

# Tools whose diff card disappears once the implementation phase was pre-approved
# (D-A). ``delete_file`` is deliberately absent: deletion is never auto-approved.
# 预审通过后可自动执行的写工具；delete_file 不在其中，删除始终逐次确认。
WRITE_TOOL_NAMES = frozenset(("write_file", "edit_file"))

# Tools that put project source into a prompt: forbidden in restricted mode.
# 会把项目源码读进提示词的工具：受限模式下禁止。
PROJECT_READ_TOOLS = frozenset(("read_file", "list_dir", "search_code", "code_navigation"))

# Capabilities this Core advertises for the 3.5-3.7 contracts.  A Shell that does
# not declare them keeps working, but never gains automatic command authority.
# 3.5-3.7 新增合约能力；未声明的旧 Shell 仍可聊天，但拿不到自动执行权。
TASK_OUTCOMES_CAPABILITY = "task-outcomes-v1"
COMMAND_POLICY_CAPABILITY = "command-policy-v1"
ROOT_BUDGET_CAPABILITY = "root-budget-v1"
INDEX_POLICY_CAPABILITY = "index-policy-v1"
VERIFICATION_CAPABILITY = "verification-evidence-v1"
NAVIGATION_CAPABILITY = "code-navigation-v1"

# The task id of the chat currently being executed (used when forwarding tool
# invocations so the IDE can group UI cards per task).
# 当前执行的 chat 任务 id，供转发工具调用时携带给 IDE 分组展示。
_current_task = contextvars.ContextVar("current_task", default="")


def _error_text(exc: BaseException) -> str:
    """Never hand the Shell an empty message: httpcore timeouts carry none."""
    return str(exc).strip() or type(exc).__name__


# Error code -> the stop reason the UI shows.  A code alone cannot explain why a
# turn ended, and "unknown error" hides the difference between a refusal and a
# provider outage.
# 错误码 → 停止原因：两者不能混为一谈，否则拒绝执行与服务端故障看起来一样。
_ERROR_STOP_REASONS = {
    ErrorCode.CONTEXT_OVERFLOW: StopReason.CONTEXT_EXHAUSTED,
    ErrorCode.USAGE_EXHAUSTED: StopReason.BUDGET_EXHAUSTED,
    ErrorCode.TRUST_REQUIRED: StopReason.PERMISSION_DENIED,
    ErrorCode.NOT_AUTHORIZED: StopReason.PERMISSION_DENIED,
    ErrorCode.CANCELLED: StopReason.USER_CANCELLED,
}


def _stop_reason_for(code: str) -> str:
    return _ERROR_STOP_REASONS.get(str(code or ""), StopReason.PROVIDER_ERROR)


class RpcServer:
    def __init__(self, project_id: str, data_dir: str) -> None:
        self.project_id = project_id
        self.data_dir = data_dir
        self.project_root = os.environ.get("AGENT_PROJECT_ROOT") or None
        self.config = ChatConfig()
        self.store = SessionStore(data_dir)
        self.search = SessionSearch(os.path.join(data_dir, "sessions.db"))
        self.sessions = SessionManager(self.store,
                                       on_saved=self._on_session_saved,
                                       on_deleted=self._on_session_deleted)
        self.usage = UsageLog(os.environ.get("AGENT_USAGE_DIR") or default_log_dir())
        self.tools = ToolRegistry()
        self.memory = MemoryService(self.project_root, data_dir)
        self.index = CodeIndexService(self.project_root, data_dir, lambda: self.config)
        # Restricted workspaces never read source into prompts or embeddings.
        # 受限工作区不把源码读进提示词或向量库。
        self.index.set_trust_gate(self._index_block_reason)
        self.skills = SkillService(SkillLoader(self.project_root))
        self.mcp = MCPManager(self.project_root)
        self.mcp.set_confirm(self._confirm_via_shell)
        self._mcp_settings: List[Any] = []
        self._pending_confirms: Dict[str, asyncio.Future] = {}
        # askId -> future; the Shell answers with ask/userAnswer.
        # askId → future：Shell 用 ask/userAnswer 回答。
        self._pending_asks: Dict[str, asyncio.Future] = {}
        # What the Shell advertised in ide/hello. A Shell that does not know ask/user
        # would leave the turn waiting, so ask_user degrades to "no UI" instead.
        # Shell 在 ide/hello 里声明支持的能力；没声明就不发 ask/user，避免白等一轮。
        self._shell_capabilities: set = set()
        self.change_summaries = ChangeSummaries(self.sessions, lambda: self._shell_capabilities)
        self._tasks: Dict[str, asyncio.Task] = {}
        self._cancelling_tasks: set = set()
        # taskId -> sessionId, so deleting a conversation can stop its running task.
        # taskId → sessionId：删除历史会话时据此取消该会话在跑的任务。
        self._task_sessions: Dict[str, str] = {}
        self.executions = RemoteExecutions(self._send_notification, lambda: self._shell_capabilities)
        # ---- 3.5-3.7 reliability state -----------------------------------------
        # Process identity: a frame from an older epoch may not complete a new task.
        # 进程世代：旧世代的事件不能完成新任务。
        self.epoch = uuid.uuid4().hex[:8]
        self.trust = TrustService(self.project_root)
        self.grants = GrantStore(project_id)
        self.working = WorkingSetRegistry()
        # Reservations are mirrored into runtime-v1 ``llm_requests`` so a restart
        # can report what was actually spent and what is still uncertain.
        # 预留同时写入 runtime-v1 的 llm_requests，重启后能分辨已结算与仍不确定。
        self.budgets = BudgetRegistry(store_factory=self._runtime_store)
        # Durable runtime records; a broken store degrades to "no recovery view"
        # instead of stopping chat, but never pretends an attempt settled.
        # 持久化运行时记录：存储损坏时降级为“没有恢复视图”，绝不假装已结算。
        self.runtime: Optional[RuntimeStore] = None
        try:
            self.runtime = RuntimeStore(data_dir, project_id=project_id)
            self.runtime.ensure_capacity()
            self._interrupted_at_start = self.runtime.recover_after_restart()
        except Exception:  # pragma: no cover - disk quota/permissions
            LOGGER.exception("runtime store unavailable; recovery view disabled")
            self.runtime = None
            self._interrupted_at_start = []
        self.reconciler = Reconciler(self.runtime) if self.runtime is not None else None
        self.recovery = RecoveryService(self.runtime) if self.runtime is not None else None
        self.verifications = VerificationService(self.runtime, self.project_root)
        self._config_digest = ""
        self._task_outcomes: Dict[str, Dict[str, Any]] = {}
        # invocationId -> what the Core knew before dispatch. Verification facts
        # are only trusted when they tie back to an intent the Core itself made.
        # 调用 id → 派发前 Core 自己记录的事实；无法追溯的事后说法不能当证据。
        self._invocation_intents: Dict[str, Dict[str, Any]] = {}
        self._lines: Optional[asyncio.Queue] = None
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._out_lock = threading.Lock()
        self._closing = False
        self._index_task: Optional[asyncio.Task] = None
        # Fire-and-forget work (memory capture) outlives the chat task itself.
        # 后台任务（记忆候选抽取）需要持有引用，否则可能被回收。
        self._background: set = set()
        self._register_shell_tools()
        todo_tools.register_tools(self.tools, self._publish_todos)
        ask_tools.register_tools(self.tools, self._ask_via_shell)
        self.memory.register_tools(self.tools)
        self.index.register_tools(self.tools)
        self.skills.register_tools(self.tools)
        self.subagents = SubagentService(
            SubagentLoader(self.project_root), self.tools,
            get_config=self._task_config,
            get_provider=self._wrap_provider,
            on_event=self._on_subagent_event,
        )
        self.subagents.register_tools(self.tools)
        self.teams = TeamService(
            TeamLoader(self.project_root), self.subagents,
            get_config=self._task_config,
            preapprove_fn=self._preapprove_via_shell,
            on_artifact=self._publish_artifact,
            on_event=self._on_subagent_event,
        )
        self.teams.register_tools(self.tools)

    def _task_config(self) -> ChatConfig:
        return current_execution.get().config or self.config

    def _register_shell_tools(self) -> None:
        proxy = RemoteToolProxy(self._invoke_shell_tool, manages_timeout=True)
        # Kept for tools advertised later, once the Shell declares a capability.
        # 保留代理：有些工具要等 Shell 声明能力后才会注册。
        self._shell_proxy = proxy
        for tool_def in SHELL_TOOLS:
            self.tools.register(tool_def, proxy)
        self._sync_navigation_tool()

    def _sync_navigation_tool(self) -> None:
        """``code_navigation`` exists only where the Shell can answer it.

        Registering it unconditionally would offer the model a tool whose every
        call returns ``unsupported`` — and a tool that can never succeed invites
        the model to keep retrying instead of falling back to ``read_file``.
        """
        registry = getattr(self, "tools", None)
        proxy = getattr(self, "_shell_proxy", None)
        if registry is None or proxy is None:
            return
        if NAVIGATION_CAPABILITY in getattr(self, "_shell_capabilities", set()):
            registry.register(NAVIGATION_TOOL, proxy)
        else:
            registry.unregister(NAVIGATION_TOOL.name)

    # ------------------------------------------------------------------ io

    def _send(self, payload: Dict[str, Any]) -> None:
        line = dumps(payload)
        with self._out_lock:
            try:
                sys.stdout.write(line + "\n")
                sys.stdout.flush()
            except (BrokenPipeError, ValueError):
                self._closing = True

    def _send_notification(self, method: str, params: Optional[Dict[str, Any]] = None) -> None:
        self._send(make_notification(method, params))

    def _start_stdin_reader(self) -> None:
        loop = asyncio.get_running_loop()
        self._loop = loop
        self._lines = asyncio.Queue()

        def _reader() -> None:
            try:
                for raw in sys.stdin:
                    loop.call_soon_threadsafe(self._lines.put_nowait, raw)
            except Exception:  # pragma: no cover - defensive
                LOGGER.exception("stdin reader crashed")
            finally:
                loop.call_soon_threadsafe(self._lines.put_nowait, None)

        threading.Thread(target=_reader, name="stdin-reader", daemon=True).start()

    # ----------------------------------------------------------------- run

    async def run(self) -> None:
        self._start_stdin_reader()
        self._send_notification("core/hello", {
            "protocolVersion": PROTOCOL_VERSION,
            "coreVersion": CORE_VERSION,
            "projectId": self.project_id,
            "epoch": self.epoch,
            "capabilities": ["chat", "parallel-tools", "tokenizer", "codesoup",
                             "memory", "skill", "mcp", "subagent", "inline",
                             "code-index", "session-store", "terminal",
                             "session-search", "memory-pending", "usage",
                             "ask-user", "team", LIFECYCLE_CAPABILITY, REVIEW_CAPABILITY,
                             TRUST_CAPABILITY, COMMAND_POLICY_CAPABILITY,
                             RECONCILE_CAPABILITY, TASK_OUTCOMES_CAPABILITY,
                             INDEX_POLICY_CAPABILITY, NAVIGATION_CAPABILITY,
                             VERIFICATION_CAPABILITY, ROOT_BUDGET_CAPABILITY],
            "native": native_info(),
            "trust": self.trust.payload(),
        })
        LOGGER.info("agent core %s started (project=%s, epoch=%s)",
                    CORE_VERSION, self.project_id, self.epoch)
        if self._interrupted_at_start:
            # Startup order (3.5 §7): expose interrupted tasks instead of resuming them.
            # 启动顺序：只把中断任务摆出来，不自动重放。
            self._send_notification("task/interrupted", {
                "tasks": [{"taskId": item.get("task_id"),
                           "sessionId": item.get("session_id"),
                           "outcome": item.get("outcome") or "interrupted",
                           "stopReason": StopReason.PROCESS_LOST}
                          for item in self._interrupted_at_start],
            })

        # Indexing historical conversations reads many files, so it runs in a
        # worker thread and reports progress; a failure only costs search.
        # 历史会话建索引读大量文件，放到工作线程并上报进度；失败只影响检索。
        self._index_task = asyncio.create_task(self._reindex_sessions())

        heartbeat = asyncio.create_task(self._heartbeat())
        try:
            while not self._closing:
                raw = await self._lines.get()
                if raw is None:
                    LOGGER.info("stdin closed, shutting down")
                    break
                line = raw.strip()
                if not line:
                    continue
                try:
                    message = json.loads(line)
                except json.JSONDecodeError:
                    LOGGER.warning("drop invalid frame: %r", line[:200])
                    continue
                await self._dispatch(message)
        finally:
            heartbeat.cancel()
            if self._index_task is not None:
                self._index_task.cancel()
            tasks = list(self._tasks.values()) + list(self._background)
            self._cancel(None)
            for task in list(self._background):
                task.cancel()
            await asyncio.gather(heartbeat, *(tasks + ([self._index_task] if self._index_task else [])),
                                 return_exceptions=True)
            await self.mcp.shutdown()
            LOGGER.info("agent core stopped")

    async def _heartbeat(self) -> None:
        while True:
            await asyncio.sleep(HEARTBEAT_SECONDS)
            self._send_notification("agent/ping", {})

    # ------------------------------------------------------------- dispatch

    async def _dispatch(self, message: Dict[str, Any]) -> None:
        method = message.get("method")
        req_id = message.get("id")
        params = message.get("params") or {}

        if method is None:
            return  # response to a core-initiated request; nothing to do yet

        frame_epoch = message.get("epoch")
        if (frame_epoch and method in ("tool/result", "tool/progress")
                and str(frame_epoch) != getattr(self, "epoch", "")):
            # An older process generation cannot settle this task's invocation.
            # 旧世代的事件不能结算新任务的调用。
            LOGGER.warning("drop %s from stale epoch %s", method, frame_epoch)
            return

        if req_id is None:
            await self._handle_notification(method, params)
            return

        # Long-running requests run as tasks so the stdin loop keeps serving
        # chat/cancel, tool/result and other inline completion calls.
        # 长耗时请求放到后台任务，避免阻塞 stdin 循环（否则编辑器补全会卡住聊天）。
        if method == "inline/complete":
            asyncio.create_task(self._run_inline(req_id, params))
            return
        if method == "index/build":
            asyncio.create_task(self._run_index_build(req_id, params))
            return

        try:
            started = time.monotonic()
            result = await self._handle_request(method, params)
            elapsed = time.monotonic() - started
            # A slow request parks the stdin loop for everything else; name it in the log.
            # 慢请求会堵住 stdin 循环，其余请求（含 tool/result）都等着：记下方法名与耗时。
            if elapsed > 2.0:
                LOGGER.warning("slow request %s took %.1fs", method, elapsed)
            else:
                LOGGER.debug("request %s ok in %.0fms", method, elapsed * 1000)
            self._send(make_response(req_id, result))
        except RpcError as exc:
            self._send(make_error(req_id, exc.code, _error_text(exc)))
        except Exception as exc:  # pragma: no cover - defensive
            LOGGER.exception("request %s failed", method)
            self._send(make_error(req_id, ErrorCode.INTERNAL_ERROR, _error_text(exc)))

    async def _handle_request(self, method: str, params: Dict[str, Any]) -> Dict[str, Any]:
        if method == "chat/start":
            return await self._chat_start(params)
        if method == "ping":
            return {"pong": True}
        if method in ("changes/update", "changes/snapshot"):
            return self.change_summaries.receive(method, params)
        if method == "tool/result":
            return self._tool_result(params)
        if method == "tool/progress":
            return self.executions.progress(params)
        if method == "agent/confirmResult":
            return self._confirm_result(params)
        if method == "ask/userAnswer":
            return self._ask_result(params)
        if method == "index/status":
            return self.index.status()
        if method == "session/list":
            return {"sessions": self.sessions.list_sessions()}
        if method == "session/get":
            return self.sessions.detail(str(params.get("sessionId") or ""))
        if method == "session/delete":
            session_id = str(params.get("sessionId") or "")
            if REVIEW_CAPABILITY in self._shell_capabilities:
                self.change_summaries.require_ready(session_id)
            if any(owner == session_id and tid in self._tasks and not self._tasks[tid].done()
                   for tid, owner in self._task_sessions.items()) or self.executions.unresolved(session_id):
                raise RpcError(ErrorCode.SESSION_BUSY, "请先停止任务并完成工具结果核对。")
            # Durable attempts matter as much as the live queue: a conversation
            # with an unknown effect cannot be deleted just because no task runs.
            # 持久化记录同样算数：还有未核对的调用时，不能仅凭“当前没在跑”就删掉会话。
            store = self._runtime_store()
            if store is not None:
                try:
                    pending = store.unresolved_for_session(session_id)
                except RuntimeStoreError:  # pragma: no cover - defensive
                    pending = []
                if pending:
                    raise RpcError("TOOL_RESULT_UNKNOWN",
                                   "该会话仍有未核对的执行记录，请先在恢复视图确认结果。")
            stored = self.sessions.get_or_create(session_id)
            if stored.review_error:
                raise RpcError("REVIEW_SYNC_REQUIRED", "请先核对本地变更账本。")
            if has_pending(stored.review_summary):
                raise RpcError("PENDING_CHANGES", "该会话仍有待处理变更，请先查看并处理。")
            # Stop the task first: its finally-block would otherwise compete with the
            # unlink and could leave the file behind on a slow disk.
            # 先停任务再删文件：任务收尾的那一刻可能把文件又写回来。
            self._cancel_session_tasks(session_id)
            freed = self.sessions.delete(session_id)
            self.change_summaries.forget(session_id)
            # Owned resolved runtime rows go with the conversation; unresolved
            # ones stay readable through recovery views.
            # 会话自己的已结算运行时记录随之清理；未决记录留给恢复视图。
            if store is not None:
                try:
                    store.forget_session(session_id)
                except RuntimeStoreError:  # pragma: no cover - never break deletion
                    LOGGER.warning("runtime rows for %s were not cleaned", session_id)
            return {"deleted": freed > 0, "freedBytes": freed}
        if method == "session/search":
            limit = int(params.get("limit") or 20)
            return {"results": self.search.search(str(params.get("query") or ""), limit)}
        if method == "memory/pending":
            return {"items": self.memory.pending_list()}
        if method == "memory/promote":
            return self._memory_promote(params)
        if method == "memory/discard":
            pending_id = str(params.get("id") or "")
            if not pending_id:
                raise RpcError(ErrorCode.PROTOCOL_ERROR, "empty id")
            discarded = self.memory.discard(pending_id)
            return {"discarded": discarded, "remaining": len(self.memory.pending_list())}
        if method == "usage/report":
            return self.usage.report(int(params.get("days") or 7))
        if method == "workspace/trust":
            return self._workspace_trust(params)
        if method == "runtime/reconcile":
            return self._runtime_reconcile(params)
        if method == "task/get":
            return self._task_get(params)
        if method == "task/continue":
            return self._task_continue(params)
        if method == "usage/status":
            return self._usage_status(params)
        if method == "verification/status":
            return self._verification_status(params)
        if method == "team/list":
            return {"teams": self.teams.list_payload()}
        if method == "team/artifacts":
            return self._team_artifacts(params)
        raise RpcError(ErrorCode.PROTOCOL_ERROR, "unknown method: %s" % method)

    # ------------------------------------------------------- trust & runtime

    def _trust(self) -> Optional[TrustService]:
        # Tests build a bare server with object.__new__; every new subsystem is
        # optional so a missing attribute degrades instead of raising.
        # 测试可能绕过构造器，新子系统一律可缺省。
        return getattr(self, "trust", None)

    def _trust_managed(self) -> bool:
        """True when the Shell explicitly advertises the trust contract.

        This is no longer a security switch: a Shell that never sent
        ``workspace/trust`` cannot vouch for the workspace, so every trust gate
        treats it as restricted (fail-closed).  It is only used where the Core
        *adds* evidence (verification records, input manifests), and a legacy
        Shell simply gets no extra bookkeeping instead of being trusted.
        旧 Shell 不能代表工作区作出信任结论，因此不再免于限制；此开关仅用于决定是否
        额外记录证据（验证记录、输入清单）。
        """
        return (self._trust() is not None
                and TRUST_CAPABILITY in getattr(self, "_shell_capabilities", set()))

    def _index_block_reason(self) -> Optional[str]:
        """Gate passed to the code index: reason text, or None when allowed."""
        trust = self._trust()
        if trust is None or trust.can_index():
            return None
        return "当前工作区处于受限模式（未授予信任），语义索引与代码检索已禁用。"

    def _refresh_config_digest(self) -> int:
        """Drop command grants when build scripts changed underneath them.

        A grant approved for ``mvn test`` under one ``pom.xml`` says nothing
        about the next one; the confirmation card promised the file that was on
        disk at approval time.
        """
        grants = getattr(self, "grants", None)
        digest = config_digest(getattr(self, "project_root", None))
        previous = getattr(self, "_config_digest", "")
        self._config_digest = digest
        if grants is None or not previous or previous == digest:
            return 0
        revoked = grants.revoke_on_config_change(digest)
        LOGGER.info("config digest %s -> %s: %d command grant(s) revoked",
                    previous, digest, revoked)
        if revoked:
            self._send_notification("workspace/grantsRevoked",
                                    {"reason": "config-changed", "digest": digest,
                                     "revoked": revoked})
        return revoked

    def _workspace_trust(self, params: Dict[str, Any]) -> Dict[str, Any]:
        """``workspace/trust``: host authority over this project."""
        trust = self._trust()
        if trust is None:  # pragma: no cover - bare server in tests
            return {"accepted": False, "reason": "trust service unavailable"}
        root = str(params.get("root") or "")
        if root and not self.project_root:
            self._bind_project_root(root)
        result = trust.apply(params)
        if result.get("accepted"):
            if not trust.is_trusted():
                # Revoking trust must not leave a live approval or a "passed" check
                # behind: both were granted by the trust being withdrawn.
                # 撤销信任时同时作废授权与验证结论。
                self.grants.revoke_all()
                self.verifications.invalidate("trust-revoked")
            elif getattr(self, "_mcp_deferred", False):
                # Servers held back while restricted may start now.
                # 受限期间被拦下的 MCP 服务现在可以启动。
                self._schedule_mcp_refresh()
            self._send_notification("workspace/trustState", {
                "trust": result, "epoch": getattr(self, "epoch", "")})
        return result

    def _runtime_store(self) -> Optional[RuntimeStore]:
        return getattr(self, "runtime", None)

    def _workspace_events(self, params: Dict[str, Any]) -> None:
        """``workspace/events``: revisioned change hints, never source content.

        The Shell owns file state; the Core only reacts — ignore rules reload, and
        earlier verification evidence becomes stale when inputs changed.
        """
        revision = params.get("revision") or params.get("eventSeq") or ""
        items = params.get("events")
        paths: List[str] = []
        if isinstance(items, list):
            for item in items:
                if isinstance(item, dict):
                    value = item.get("path") or item.get("relativePath")
                    if value:
                        paths.append(str(value))
                elif isinstance(item, str):
                    paths.append(item)
        elif isinstance(params.get("paths"), list):
            paths = [str(value) for value in params["paths"] if isinstance(value, str)]
        ignore_changed = any(
            path.replace("\\", "/").endswith((".gitignore", ".agentignore"))
            or "/.gitignore" in path.replace("\\", "/") for path in paths)
        if ignore_changed:
            # A policy change must apply immediately; old vectors are not eligible
            # until the next validated generation publishes.
            # 忽略规则变更要立即生效，旧向量等下一次发布后才能用。
            self.index.refresh_policy()
            self._send_notification("index/policyChanged", {
                "revision": revision, "policy": self.index.policy().summary()})
        if paths:
            self.verifications.invalidate("workspace-changed")
        LOGGER.debug("workspace events: revision=%s paths=%d", revision, len(paths))

    def _runtime_reconcile(self, params: Dict[str, Any]) -> Dict[str, Any]:
        reconciler = getattr(self, "reconciler", None)
        if reconciler is None:
            raise RpcError(ErrorCode.RUNTIME_STORE_FAILED,
                           "运行时存储不可用，无法核对执行记录；请查看本地历史。")
        return reconciler.receive(params)

    def _task_get(self, params: Dict[str, Any]) -> Dict[str, Any]:
        task_id = str(params.get("taskId") or "")
        if not task_id:
            raise RpcError(ErrorCode.PROTOCOL_ERROR, "empty taskId")
        recovery = getattr(self, "recovery", None)
        if recovery is None:
            raise RpcError(ErrorCode.RUNTIME_STORE_FAILED, "运行时存储不可用，无法读取任务。")
        payload = recovery.inspect(task_id)
        payload["outcome"] = (payload.get("task") or {}).get("outcome") or ""
        payload["workingSet"] = self.working.for_task(task_id).payload()
        payload["budget"] = self.budgets.snapshot(task_id)
        payload["verification"] = self.verifications.status_for(task_id)
        return payload

    def _task_continue(self, params: Dict[str, Any]) -> Dict[str, Any]:
        """Create a *new* task linked to the old one; the old one is never resumed."""
        task_id = str(params.get("taskId") or "")
        if not task_id:
            raise RpcError(ErrorCode.PROTOCOL_ERROR, "empty taskId")
        recovery = getattr(self, "recovery", None)
        store = self._runtime_store()
        if recovery is None or store is None:
            raise RpcError(ErrorCode.RUNTIME_STORE_FAILED, "运行时存储不可用，无法继续任务。")
        new_task_id = uuid.uuid4().hex[:12]
        payload = recovery.continuation(task_id, new_task_id)
        session_id = str(payload.get("sessionId") or params.get("sessionId") or "")
        try:
            store.begin_task(new_task_id, session_id, payload.get("userRequest") or "",
                             continuation_of=task_id)
        except RuntimeStoreError as exc:
            raise RpcError(ErrorCode.RUNTIME_STORE_FAILED, str(exc))
        return payload

    def _usage_status(self, params: Dict[str, Any]) -> Dict[str, Any]:
        task_id = str(params.get("taskId") or "")
        store = self._runtime_store()
        usage = None
        if store is not None and task_id:
            try:
                usage = store.usage_totals(task_id)
            except RuntimeStoreError:  # pragma: no cover - defensive
                usage = None
        return {
            "taskId": task_id,
            "capability": ROOT_BUDGET_CAPABILITY,
            "budget": self.budgets.snapshot(task_id) if task_id else None,
            "usage": usage,
        }

    def _verification_status(self, params: Dict[str, Any]) -> Dict[str, Any]:
        task_id = str(params.get("taskId") or "")
        store = self._runtime_store()
        records: List[Dict[str, Any]] = []
        if store is not None and task_id:
            try:
                records = store.verifications_for(task_id)
            except RuntimeStoreError:  # pragma: no cover - defensive
                records = []
        return {"taskId": task_id, "status": self.verifications.status_for(task_id),
                "records": records, "capability": VERIFICATION_CAPABILITY}

    def _team_artifacts(self, params: Dict[str, Any]) -> Dict[str, Any]:
        """Blackboard replay for a reopened conversation; unknown id reads empty."""
        session = self.sessions.get(str(params.get("sessionId") or "default"))
        items = session.artifacts if session is not None else []
        kind = str(params.get("kind") or "").strip().lower()
        runs = session.team_runs if session is not None else []
        return {
            "artifacts": [item for item in items if not kind or item.get("kind") == kind],
            "teamRuns": list(runs),
        }

    def _memory_promote(self, params: Dict[str, Any]) -> Dict[str, Any]:
        pending_id = str(params.get("id") or "")
        if not pending_id:
            raise RpcError(ErrorCode.PROTOCOL_ERROR, "empty id")
        keywords = params.get("keywords")
        if isinstance(keywords, str):
            keywords = [part.strip() for part in keywords.split(",") if part.strip()]
        if not isinstance(keywords, list):
            keywords = None
        try:
            return self.memory.promote(
                pending_id,
                content=(params.get("content") or None),
                title=(params.get("title") or None),
                category=(params.get("category") or None),
                keywords=keywords,
            )
        except KeyError:
            raise RpcError(ErrorCode.PROTOCOL_ERROR,
                           "pending memory not found: %s" % pending_id)
        except ValueError as exc:
            raise RpcError(ErrorCode.PROTOCOL_ERROR, str(exc))

    # ---------------------------------------------------------- session index

    def _on_session_saved(self, session_id: str, title: str, content: str,
                          updated_at: int) -> None:
        self.search.index(session_id, title, content, updated_at)

    def _on_session_deleted(self, session_id: str) -> None:
        self.search.remove(session_id)

    async def _reindex_sessions(self) -> None:
        """One-time migration: index conversations saved by older versions."""
        try:
            total = await asyncio.to_thread(self._index_all_documents)
        except Exception:  # pragma: no cover - a broken index must not stop the Core
            LOGGER.exception("session reindex failed")
            return
        if total:
            LOGGER.info("session index ready (%d conversations)", total)
        self._send_notification("session/indexProgress",
                                {"done": total, "total": total, "finished": True})

    def _index_all_documents(self) -> int:
        def progress(done: int, changed: int) -> None:
            # Progress only; the Shell shows a one-line hint while it runs.
            self._send_notification("session/indexProgress",
                                    {"done": done, "total": 0, "changed": changed})

        return self.search.index_many(self.store.iter_documents(), progress)

    def _tool_result(self, params: Dict[str, Any]) -> Dict[str, Any]:
        key = str(params.get("invocationId") or params.get("toolCallId") or "")
        intent = getattr(self, "_invocation_intents", {}).get(key)
        received = self.executions.result(params)
        if not received["received"]:
            # A duplicate or orphan frame cannot settle anything, and it must not
            # create evidence either.
            diagnostics.emit("remote_orphan", call=params.get("invocationId") or params.get("toolCallId"),
                             ok=params.get("ok"), error=diagnostics.brief(params.get("error")))
            return received
        if intent is not None:
            getattr(self, "_invocation_intents", {}).pop(key, None)
        self._settle_invocation(params, intent, key)
        return received

    # --------------------------------------------------------- verification

    def _note_invocation_intent(self, invocation: str, task_id: str, call: ToolCall,
                                execution: Optional[Dict[str, Any]]) -> None:
        """Remember the Core-side facts a later result may cite as evidence."""
        pending = getattr(self, "_invocation_intents", None)
        if pending is None:
            self._invocation_intents = {}
            pending = self._invocation_intents
        if len(pending) > 256:
            # Unresolved calls are kept by the runtime store; this map is a cache.
            for stale in list(pending)[:64]:
                pending.pop(stale, None)
        entry: Dict[str, Any] = {
            "taskId": task_id,
            "toolName": call.name,
            "startedAt": time.time(),
        }
        if call.name == "run_command" and execution is not None:
            entry.update({
                "mode": execution.get("mode"),
                "executable": execution.get("executable"),
                "args": list(execution.get("args") or []),
                "cwd": execution.get("cwd"),
                "requestHash": execution.get("requestHash"),
            })
            if self._trust_managed() and VERIFICATION_CAPABILITY in self._shell_capabilities:
                entry["manifestBefore"] = input_manifest(self.project_root)
        pending[invocation] = entry

    def _settle_invocation(self, params: Dict[str, Any],
                           intent: Optional[Dict[str, Any]],
                           invocation_id: str = "") -> None:
        """Post-result bookkeeping: durable settlement, evidence, staleness.

        The runtime row has to be settled here and not only during reconciliation:
        the intent was made durable *before* the effect boundary, so leaving it
        unresolved would keep every tool call looking unproven and block deleting
        the conversation that owns it.
        意图在执行前已落盘，正常结果也必须在这里结算，否则每次调用都永远悬空。
        """
        store = self._runtime_store()
        if store is not None and invocation_id:
            state = str(params.get("state")
                        or ("succeeded" if params.get("ok") is True else "failed"))
            if state not in SETTLED_STATES and state != UNKNOWN_STATE:
                state = "failed"
            refs = params.get("changeRefs")
            try:
                store.settle_invocation(
                    invocation_id, state,
                    [str(value) for value in refs] if isinstance(refs, list) else [])
            except RuntimeStoreError:
                # Keeping it unresolved is the honest outcome; never claim completion.
                # 写不进就保持未决，不能谎称已完成。
                LOGGER.warning("failed to settle invocation %s", invocation_id)
        if not intent:
            return
        task_id = str(intent.get("taskId") or params.get("taskId") or "")
        tool_name = str(intent.get("toolName") or params.get("toolName") or "")
        if tool_name == "run_command":
            self._record_verification(params, intent, task_id)
        elif (tool_name in WRITE_TOOL_NAMES or tool_name in ("delete_file", "revert_file")) \
                and params.get("ok") is True:
            # A source edit makes earlier passing checks stale immediately.
            # 源码被修改后，之前通过的检查立即降为 stale。
            self.verifications.invalidate("source-changed", task_id)

    def _record_verification(self, params: Dict[str, Any], intent: Dict[str, Any],
                             task_id: str) -> Optional[Dict[str, Any]]:
        facts = params.get("verification")
        if not isinstance(facts, dict):
            # No structured facts: a "tests passed" sentence is not evidence.
            return None
        trust = self._trust()
        if trust is None or not self._trust_managed() or not trust.can_execute():
            # Only a trusted shell adapter creates factual records.
            return None
        config = self._task_config()
        mode = VerificationService.mode(getattr(config, "verification_mode", ""))
        if mode == "off":
            return None
        profile = VerificationProfile.parse(facts)
        if profile is None:
            # The Shell may report only {profileId, exitCode}; identity then comes from
            # the profile id plus the executable Core recorded at dispatch time.
            # Shell 可能只报 profileId 与退出码，可执行身份由 Core 侧的派发记录补齐。
            profile = VerificationProfile(
                profile_id=str(facts.get("profileId") or "adhoc"),
                executable=str(facts.get("executable") or intent.get("executable") or ""),
                args=[str(item) for item in (facts.get("args") or intent.get("args") or [])],
                label=str(facts.get("label") or ""))
        approved = VerificationService.profiles(
            getattr(config, "verification_profiles", []) or []).get(profile.profile_id)
        exit_code = facts.get("exitCode")
        try:
            exit_code = int(exit_code) if exit_code is not None else None
        except (TypeError, ValueError):
            exit_code = None
        status = "" if approved is not None else "inconclusive"
        manifest_after = str(facts.get("manifestAfter") or "")
        if not manifest_after and intent.get("manifestBefore"):
            manifest_after = input_manifest(self.project_root)
        record = self.verifications.record(
            task_id, profile, exit_code,
            invocation_id=str(params.get("invocationId") or ""),
            started_at=float(facts.get("startedAt") or intent.get("startedAt") or 0) or None,
            ended_at=float(facts.get("endedAt") or 0) or None,
            workspace_revision=str(facts.get("workspaceRevision") or ""),
            dirty=bool(facts.get("dirty")),
            manifest_before=str(intent.get("manifestBefore") or facts.get("manifestBefore") or ""),
            manifest_after=manifest_after, status=status)
        if approved is None:
            # Unapproved profiles still get a record, but never a passing one: the
            # profile was not authorised, so the exit code proves nothing either way.
            record["status"] = "inconclusive"
            record["invalidation"] = "profile-not-approved"
            if self.runtime is not None:
                try:
                    self.runtime.record_verification(record)
                except RuntimeStoreError:  # pragma: no cover - defensive
                    LOGGER.debug("verification downgrade not persisted", exc_info=True)
        self._send_notification("verification/recorded", {
            "taskId": task_id, "verification": {
                "verificationId": record.get("verificationId"),
                "profileId": record.get("profileId"),
                "label": record.get("label"),
                "status": record.get("status"),
                "exitCode": record.get("exitCode"),
                "invalidation": record.get("invalidation") or "",
            }})
        return record

    def _confirm_result(self, params: Dict[str, Any]) -> Dict[str, Any]:
        confirm_id = params.get("confirmId") or ""
        future = self._pending_confirms.pop(confirm_id, None)
        if future is not None and not future.done():
            future.set_result(bool(params.get("approved")))
        return {"received": True}

    def _ask_result(self, params: Dict[str, Any]) -> Dict[str, Any]:
        ask_id = params.get("askId") or ""
        future = self._pending_asks.pop(ask_id, None)
        if future is not None and not future.done():
            answers = params.get("answers")
            future.set_result({
                "skipped": bool(params.get("skipped")),
                "answers": answers if isinstance(answers, list) else [],
            })
        return {"received": True}

    async def _run_inline(self, req_id: Any, params: Dict[str, Any]) -> None:
        """Answer one ghost-text request; never raises into the dispatch loop."""
        trust = self._trust()
        if trust is not None and not trust.can_inline_complete():
            # Restricted mode: no project code goes into a completion prompt.
            # 受限模式：项目代码不会进入补全提示词。
            self._send(make_response(req_id, {"text": "", "skipped": "untrusted"}))
            return
        try:
            text = await asyncio.wait_for(
                complete_inline(
                    self.config,
                    str(params.get("prefix") or ""),
                    str(params.get("suffix") or ""),
                    str(params.get("language") or ""),
                    int(params.get("maxTokens") or 128),
                ),
                timeout=12.0,
            )
            self._send(make_response(req_id, {"text": text}))
        except asyncio.TimeoutError:
            self._send(make_response(req_id, {"text": ""}))
        except Exception:  # pragma: no cover - defensive
            LOGGER.exception("inline completion failed")
            self._send(make_response(req_id, {"text": ""}))

    async def _run_index_build(self, req_id: Any, params: Dict[str, Any]) -> None:
        blocked = self._index_block_reason()
        if blocked:
            self._send(make_error(req_id, ErrorCode.TRUST_REQUIRED, blocked))
            return

        def on_progress(done: int, total: int, path: str) -> None:
            self._send_notification("index/progress", {
                "done": done, "total": total, "path": path})

        try:
            stats = await self.index.build(full=bool(params.get("full")), progress=on_progress)
            self._send(make_response(req_id, stats))
        except RpcError as exc:
            self._send(make_error(req_id, exc.code, _error_text(exc)))
        except Exception as exc:  # pragma: no cover - defensive
            LOGGER.exception("index build failed")
            self._send(make_error(req_id, ErrorCode.INTERNAL_ERROR, _error_text(exc)))

    async def _handle_notification(self, method: str, params: Dict[str, Any]) -> None:
        if method == "tool/result":
            self._tool_result(params)
        elif method == "tool/progress":
            self.executions.progress(params)
        elif method in ("changes/update", "changes/snapshot"):
            try:
                self.change_summaries.receive(method, params)
            except RpcError as exc:
                self._send_notification("changes/error", {
                    "sessionId": params.get("sessionId") if isinstance(params, dict) else None,
                    "error": {"code": exc.code, "message": str(exc)},
                })
        elif method == "agent/confirmResult":
            self._confirm_result(params)
        elif method == "ask/userAnswer":
            self._ask_result(params)
        elif method == "settings/update":
            self._apply_settings(params)
        elif method == "chat/cancel":
            cancel_id = params.get("taskId")
            # Name the caller and the target: a long task that dies mid-LLM otherwise
            # looks self-inflicted, and the Shell cannot be questioned after the fact.
            # 取消来源与目标都落日志：长任务突然停下时不能只剩一句 cancelled。
            LOGGER.info("chat/cancel requested: task=%r running=%s",
                        cancel_id, list(self._tasks))
            diagnostics.emit("cancel_request", task=str(cancel_id or ""),
                             running=len(self._tasks))
            self._cancel(cancel_id)
        elif method == "ide/hello":
            # The Shell tells us which optional notifications it can render; ask/user is
            # only sent to a Shell that understands it.
            # Shell 声明能渲染哪些可选通知；ask/user 只发给认识它的 Shell。
            self.change_summaries.reset()
            capabilities = params.get("capabilities")
            if isinstance(capabilities, list):
                self._shell_capabilities = {str(item) for item in capabilities}
            self._shell_epoch = str(params.get("epoch") or "")
            self._sync_navigation_tool()
            # A new Shell may sit on a different checkout of the build scripts.
            # 新 Shell 可能对应不同的构建脚本版本。
            self._refresh_config_digest()
            trust = self._trust()
            if trust is not None and TRUST_CAPABILITY not in self._shell_capabilities:
                # Legacy shell: chatting keeps working, automatic authority does not.
                # 旧 Shell：聊天照旧，但拿不到自动执行权。
                trust.mark_unmanaged()
                LOGGER.info("ide hello without %s: unmanaged (no auto commands)",
                            TRUST_CAPABILITY)
            LOGGER.info("ide hello: %s", params)
        elif method == "workspace/trust":
            self._workspace_trust(params)
        elif method == "workspace/events":
            self._workspace_events(params)
        else:
            LOGGER.debug("unhandled notification: %s", method)

    # ------------------------------------------------------------- handlers

    def _apply_settings(self, params: Dict[str, Any]) -> None:
        allowed = set(ChatConfig.model_fields.keys())
        # Merge onto the current config so partial payloads (e.g. switching only the model)
        # keep max_iterations / mcp_servers / temperature instead of resetting to defaults.
        # 合并到现有配置：只切换模型等字段时，不清空 max_iterations / mcp_servers 等已有值。
        data = self.config.model_dump()
        data.update({k: v for k, v in params.items() if k in allowed})
        try:
            self.config = ChatConfig(**data)
            LOGGER.info("settings updated: provider=%s model=%s",
                        self.config.provider, self.config.model)
        except Exception:
            LOGGER.exception("invalid settings payload: %s", data)
            return

        servers = parse_servers(self.config.mcp_servers or [])
        if [s.dict() for s in servers] != [s.dict() for s in self._mcp_settings]:
            self._mcp_settings = servers
            self._schedule_mcp_refresh()
        # Settings can move the project or rewrite build files; stale approvals
        # must not survive that change.
        # 设置可能换项目或改构建文件，旧授权不能继续生效。
        self._refresh_config_digest()

    def _schedule_mcp_refresh(self) -> None:
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:  # pragma: no cover - called outside the loop
            return
        loop.create_task(self._refresh_mcp())

    async def _refresh_mcp(self) -> None:
        # A restricted workspace starts no MCP server: those processes come from
        # project-supplied config, so the host's trust answer must come first.
        # A Shell that never advertised trust cannot give that answer either.
        # 受限工作区不启动 MCP：进程来自项目提供的配置，必须先有信任结论；
        # 未声明信任合约的旧 Shell 同样拿不到这个结论，因此按受限处理。
        trust = self._trust()
        if trust is not None and not trust.is_trusted():
            self._mcp_deferred = True
            LOGGER.info("MCP refresh deferred: workspace is restricted")
            return
        self._mcp_deferred = False
        try:
            await self.mcp.refresh(self.tools, self._mcp_settings)
        except Exception:  # pragma: no cover - never break the chat loop
            LOGGER.exception("MCP refresh failed")

    async def _chat_start(self, params: Dict[str, Any]) -> Dict[str, Any]:
        session_id = str(params.get("sessionId") or "default")
        trust = self._trust()
        if trust is not None and TRUST_CAPABILITY in self._shell_capabilities:
            # A shell that understands trust must have granted it before work starts.
            # 声明了信任合约的 Shell，必须先授信才能开始工作。
            trust.require("chat")
        if any(owner == session_id and tid in self._tasks and not self._tasks[tid].done()
               for tid, owner in self._task_sessions.items()):
            raise RpcError(ErrorCode.SESSION_BUSY, "该会话仍有任务正在执行或收尾。")
        if self.executions.unresolved(session_id):
            raise RpcError("TOOL_RESULT_UNKNOWN", "该会话存在状态待核对的工具操作，请先核对结果。")
        user_input = (params.get("message") or "").strip()
        if not user_input:
            raise RpcError(ErrorCode.PROTOCOL_ERROR, "empty message")

        session = self.sessions.get_or_create(session_id)
        if REVIEW_CAPABILITY in self._shell_capabilities:
            if not number(params.get("reviewRevision")):
                raise RpcError("REVIEW_SYNC_REQUIRED", "缺少启动时的变更摘要版本。")
            self.change_summaries.require_ready(session_id, params["reviewRevision"])
        elif session.review_error:
            raise RpcError("REVIEW_SYNC_REQUIRED", "变更摘要损坏，请使用支持审阅的客户端重新核对。")
        # The first message names the conversation in the history list.
        # 第一条消息决定会话在历史列表里的标题。
        if not session.title:
            session.title = make_title(user_input)
        session.touch()
        snapshot = params.get("contextSnapshot")
        if snapshot:
            try:
                parsed = ContextSnapshot(**snapshot)
                session.last_context = parsed
                self._bind_project_root(parsed.project_root)
            except Exception:
                LOGGER.warning("ignored invalid context snapshot")

        task_id = uuid.uuid4().hex[:12]
        skill_name = (params.get("skill") or "").strip()
        config = self.config.model_copy(deep=True)
        # Durable intent first: the Shell may be acknowledged only after the task
        # exists, otherwise a crash leaves a conversation with no runtime trace.
        # 先落盘再应答：否则崩溃后只剩对话可看，没有运行时痕迹。
        store = self._runtime_store()
        if store is not None:
            try:
                store.begin_task(task_id, session_id, user_input,
                                 config_digest=config_digest(self.project_root),
                                 trust_epoch=(trust.epoch if trust is not None else 0))
            except RuntimeStoreError as exc:
                raise RpcError(ErrorCode.RUNTIME_STORE_FAILED, str(exc))
        constraints = params.get("constraints")
        working = getattr(self, "working", None)
        if working is not None:
            task_set = working.for_task(task_id)
            task_set.revision = str(params.get("workspaceRevision") or "")
            if isinstance(constraints, list):
                for item in constraints[:24]:
                    task_set.add_constraint(str(item))
            task_set.set_todos(session.todos)
        task = asyncio.create_task(self._run_task(task_id, session, user_input, skill_name, config))
        self._tasks[task_id] = task
        self._task_sessions[task_id] = session_id
        task.add_done_callback(lambda _t, tid=task_id: self._forget_task(tid))
        return {"taskId": task_id}

    def _forget_task(self, task_id: str) -> None:
        self._cancelling_tasks.discard(task_id)
        self._tasks.pop(task_id, None)
        self._task_sessions.pop(task_id, None)

    def _cancel_session_tasks(self, session_id: str) -> None:
        """Cancel every running task that belongs to one conversation."""
        if not session_id:
            return
        for task_id, owner in list(self._task_sessions.items()):
            if owner != session_id:
                continue
            task = self._tasks.get(task_id)
            if task is not None and not task.done():
                # Deleting a conversation from history stops its running task too: name the
                # pair, otherwise a killed long task looks like a stop-button press.
                # 删除历史会话会连带停掉在跑的任务：记下这对 id，避免和「停止」按钮混淆。
                LOGGER.info("cancelling task %s (session %s deleted)", task_id, session_id)
                diagnostics.emit("cancel_request", task=task_id, reason="session-delete")
                self._cancel(task_id)

    def _bind_project_root(self, project_root: Optional[str]) -> None:
        """Rebind memory to the IDE project once the shell reports it."""
        if not project_root or project_root == self.project_root:
            return
        self.project_root = project_root
        self.memory = MemoryService(project_root, self.data_dir)
        self.memory.register_tools(self.tools)
        self.index.set_project_root(project_root)
        # Grants were bound to the old root's build files; the new root starts clean.
        # 旧授权绑定到原项目根的构建文件，换项目后一律作废。
        self._refresh_config_digest()
        self.skills = SkillService(SkillLoader(project_root))
        self.skills.register_tools(self.tools)
        self.mcp.set_project_root(project_root)
        self._schedule_mcp_refresh()
        self.subagents.loader.set_project_root(project_root)
        self.teams.loader.set_project_root(project_root)

    async def _run_task(self, task_id: str, session: Session, user_input: str,
                        skill_name: str = "", config: Optional[ChatConfig] = None) -> None:
        config = config or self.config.model_copy(deep=True)
        execution_token = current_execution.set(ExecutionContext(
            session_id=session.session_id, task_id=task_id, agent_id=uuid.uuid4().hex,
            config=config, user_input=user_input, review_summary=session.review_summary))
        task_token = _current_task.set(task_id)
        # todo_write writes into the session of the running chat.
        # todo_write 写入当前会话的清单，任务结束随会话落盘。
        todo_token = todo_tools.bind_session(session)
        # Team tools share the same session; the run id scopes pre-approval.
        # 团队工具写入同一会话；run id 用于限定预审通过的范围。
        team_token = team_tools.bind_session(session)
        run_token = team_tools.bind_run(task_id)
        team = self.teams.active_team()
        team_record: Optional[Dict[str, Any]] = None
        if team is not None:
            team_record = {
                "teamRunId": task_id,
                "team": team.name,
                "startedAt": int(time.time() * 1000),
                "members": [member.role for member in team.members],
            }
            session.team_runs.append(team_record)
            del session.team_runs[:-20]
        started = time.monotonic()
        tool_calls = 0
        usage_total: Dict[str, Any] = {}
        ok = False
        error_text = ""
        # One JSONL trace per task: tool calls, shell round trips, dispatch failures.
        # 每个任务一份 JSONL：工具调用、Shell 往返、派发失败；完成后打印摘要与文件路径。
        trace = diagnostics.start(task_id, session.session_id)
        trace_token = diagnostics.bind(trace)
        if trace is not None:
            trace.event("task_start", model=config.model,
                        provider=config.provider,
                        team=(team.name if team is not None else None),
                        skill=(skill_name or None), tools=len(self.tools.names()),
                        message=diagnostics.brief(user_input, 300))

        async def emit_token(delta: str) -> None:
            self._send_notification("chat/token", {"taskId": task_id, "delta": delta})

        async def emit_reasoning(delta: str) -> None:
            # Thinking (reasoning_content / Ollama thinking) travels on its own channel so the
            # Shell can fold it above the answer instead of mixing it into the text.
            # 思考过程走独立通道：Shell 把它折在正文上方，而不是混进正文。
            self._send_notification("chat/reasoning", {"taskId": task_id, "delta": delta})

        async def on_tool_start(call: ToolCall) -> None:
            nonlocal tool_calls
            tool_calls += 1
            self._send_notification("chat/toolStart", {
                "taskId": task_id,
                "toolCallId": call.id,
                "invocationId": call.invocation_id,
                "agentId": current_execution.get().agent_id,
                "toolName": call.name,
                "args": call.arguments,
            })

        async def on_tool_end(call: ToolCall, result: ToolResult) -> None:
            summary = (result.content or result.error or "").strip().replace("\n", " ")
            self._send_notification("chat/toolEnd", {
                "taskId": task_id,
                "toolCallId": call.id,
                "invocationId": call.invocation_id,
                "toolName": call.name,
                "state": result.state,
                "errorCode": result.error_code,
                "ok": result.ok,
                "summary": summary[:300],
            })

        async def on_notice(text: str) -> None:
            # Provider degradations (e.g. endpoint without tool support) are surfaced
            # as a non-fatal notice instead of failing the whole task.
            self._send_notification("chat/notice", {"taskId": task_id, "text": text})

        async def on_round(frame: Dict[str, Any]) -> None:
            # ``chat/state`` keeps the Shell's recovery view current while the task
            # runs; it carries the budget plan so dropped material is visible.
            # 运行中的进度帧：带上预算计划，被丢弃的材料在界面上可见。
            payload = dict(frame)
            payload.setdefault("taskId", task_id)
            payload["epoch"] = getattr(self, "epoch", "")
            self._send_notification("chat/state", payload)

        terminal: Optional[TerminalState] = None
        stop_reason = StopReason.NORMAL
        try:
            provider = self._wrap_provider()
            team_prompt = self.teams.active_prompt_text() if team is not None else None
            # The playbook is appended to the default prompt, not replacing it: the
            # team still needs the tool-use and reporting rules of the base agent.
            # 剧本追加到默认提示词之后（不是替换），否则会丢掉工具使用与回报规范。
            base_prompt = (SYSTEM_PROMPT + "\n\n" + team_prompt) if team_prompt else None
            catalog = None if team_prompt else self.subagents.catalog_text()
            result = await run_chat(
                session, user_input, config, provider, emit_token,
                registry=self.tools, on_tool_start=on_tool_start, on_tool_end=on_tool_end,
                on_notice=on_notice,
                on_reasoning=emit_reasoning,
                on_round=on_round,
                memory_overview=self.memory.overview_text(),
                skill_instruction=self.skills.instruction_for(user_input, skill_name),
                base_prompt=base_prompt,
                subagent_catalog=catalog,
            )
            usage_total = result.usage_total if isinstance(result.usage_total, dict) else {}
            ok = True
            terminal = self._terminal_state(result, task_id, session)
            stop_reason = terminal.stop_reason
            self._send_notification("chat/finish", {
                "taskId": task_id,
                "fullText": result.content,
                "usage": result.usage,
                "usageTotal": result.usage_total,
                **terminal.payload(),
            })
            # Only a finished round can teach a memory: a cancelled one may have
            # stopped in the middle of the user's thought.
            # 只有正常结束的一轮才可能漏出可沉淀的记忆；取消的那轮可能只说了一半。
            self._spawn(self._capture_memories(session))
        except asyncio.CancelledError:
            error_text = "cancelled"
            stop_reason = StopReason.USER_CANCELLED
            self._send_notification("chat/error", {
                "taskId": task_id,
                "error": {"code": ErrorCode.CANCELLED, "message": "已取消"},
            })
        except RpcError as exc:
            error_text = _error_text(exc)
            stop_reason = _stop_reason_for(exc.code)
            self._send_notification("chat/error", {
                "taskId": task_id,
                "error": {"code": exc.code, "message": error_text},
                "stopReason": stop_reason,
            })
        except Exception as exc:  # pragma: no cover - defensive
            error_text = _error_text(exc)
            stop_reason = StopReason.PROVIDER_ERROR
            LOGGER.exception("chat task %s failed", task_id)
            self._send_notification("chat/error", {
                "taskId": task_id,
                "error": {"code": ErrorCode.LLM_ERROR, "message": error_text},
                "stopReason": stop_reason,
            })
        finally:
            todo_tools.reset_session(todo_token)
            team_tools.reset_session(team_token)
            team_tools.reset_run(run_token)
            self.teams.clear_run(task_id)
            if terminal is None:
                terminal = self._terminal_state(None, task_id, session,
                                                 stop_reason=stop_reason,
                                                 produced=False)
            self._finish_runtime(task_id, session, terminal)
            duration_ms = int((time.monotonic() - started) * 1000)
            if team_record is not None:
                team_record["ok"] = ok
                team_record["toolCalls"] = tool_calls
                team_record["durationMs"] = duration_ms
            _current_task.reset(task_token)
            if trace is not None:
                trace.finish(ok and not session.deleted, error=error_text,
                             durationMs=duration_ms, tokens=usage_total or None,
                             team=(team.name if team is not None else None))
            diagnostics.reset(trace_token)
            self.sessions.save(session)
            try:
                self._record_usage(task_id, usage_total, started, tool_calls,
                                   ok and not session.deleted)
            finally:
                current_execution.reset(execution_token)

    def _spawn(self, coroutine) -> None:
        """Keep a strong reference: a bare create_task may be collected."""
        task = asyncio.create_task(coroutine)
        self._background.add(task)
        task.add_done_callback(self._background.discard)

    # ------------------------------------------------- terminal state/usage

    def _wrap_provider(self):
        """Provider for any agent of the current root task.

        Subagents and team members bill the same root task through the same
        reservation table, so a child's tokens are counted once at the transport
        boundary — never re-added by the parent.
        """
        config = self._task_config()
        provider = build_provider(config)
        context = current_execution.get()
        task_id = context.task_id or _current_task.get()
        if not task_id:
            return provider
        budget = self._root_budget(task_id, config)
        if budget is None:
            return provider
        return BudgetedProvider(provider, budget, task_id=task_id,
                                agent_id=context.agent_id or "main")

    def _root_budget(self, task_id: str, config: ChatConfig):
        """Per-root-task budget; ``0`` disables the guard entirely."""
        budgets = getattr(self, "budgets", None)
        if budgets is None:
            return None
        try:
            limit = int(getattr(config, "root_token_budget", 0) or 0)
        except (TypeError, ValueError):
            limit = 0
        if limit <= 0:
            return None
        return budgets.budget_for(task_id, limit)

    def _terminal_state(self, result: Optional[Any], task_id: str, session: Session,
                        stop_reason: str = "", produced: bool = True) -> TerminalState:
        """Assemble the three independent dimensions for one finished task."""
        reason = stop_reason or getattr(result, "stop_reason", None) or StopReason.NORMAL
        outcome = getattr(result, "outcome", None) or outcome_for(reason, produced)
        store = self._runtime_store()
        unresolved: List[str] = []
        verifications: List[str] = []
        usage_estimated = False
        usage: Dict[str, Any] = dict(getattr(result, "usage_total", None) or {})
        if store is not None:
            try:
                unresolved = store.pending_invocation_ids(task_id)
                verifications = [str(item.get("verification_id"))
                                 for item in store.verifications_for(task_id)]
                totals = store.usage_totals(task_id)
                usage_estimated = bool(totals.get("estimated"))
                if not usage and totals.get("reportedIn"):
                    usage = {"in": totals.get("reportedIn") or 0,
                             "out": totals.get("reportedOut") or 0,
                             "total": totals.get("total") or 0}
            except RuntimeStoreError:  # pragma: no cover - defensive
                LOGGER.debug("terminal state lost runtime detail", exc_info=True)
        if reason == StopReason.USER_CANCELLED and unresolved:
            # Cancelled *and* an effect may still be in flight: not a clean stop.
            # 取消时仍有未结算的效果：不能当成干净的取消。
            outcome = Outcome.INTERRUPTED
        review = "pending" if has_pending(session.review_summary) else "none"
        return TerminalState(
            outcome=outcome,
            stop_reason=reason,
            review=review,
            verification=self.verifications.status_for(task_id),
            unresolved=unresolved,
            verifications=verifications,
            usage=usage,
            usage_estimated=usage_estimated or tokens_estimated(),
            handoff=self._handoff_card(task_id, session, review, unresolved, usage),
        )

    def _handoff_card(self, task_id: str, session: Session, review: str,
                      unresolved: List[str], usage: Dict[str, Any]) -> Dict[str, Any]:
        """What a user needs to judge a delivery without trusting prose.

        Changed files, checks that actually ran (id, label, status, exit code),
        checks that were skipped and why, and usage labelled measured/estimated.
        """
        working = getattr(self, "working", None)
        task_set = working.get(task_id) if working is not None else None
        changed = [dict(item) for item in getattr(task_set, "changed_files", []) or []][-40:]
        records: List[Dict[str, Any]] = []
        store = self._runtime_store()
        if store is not None:
            try:
                records = store.verifications_for(task_id)
            except RuntimeStoreError:  # pragma: no cover - defensive
                records = []
        checks = [{
            "verificationId": item.get("verification_id") or "",
            "profileId": item.get("profile_id") or "",
            "label": item.get("label") or "",
            "status": item.get("status") or "",
            "exitCode": item.get("exit_code"),
            "scope": item.get("scope") or "",
            "invalidation": item.get("invalidation") or "",
        } for item in records[:10]]
        skipped: List[Dict[str, str]] = []
        if not checks:
            config = self._task_config()
            suggestion = self.verifications.suggest(
                getattr(config, "verification_mode", ""),
                VerificationService.profiles(getattr(config, "verification_profiles", []) or []))
            reason = str(suggestion.get("reason") or "")
            if reason:
                skipped.append({"reason": reason, "profileId": str(
                    (suggestion.get("suggestion") or {}).get("profileId") or "")})
        return {
            "changedFiles": changed,
            "review": review,
            "checks": checks,
            "skippedChecks": skipped,
            "unresolved": list(unresolved),
            "usage": {
                "tokens": int(usage.get("total") or 0),
                "measured": not (tokens_estimated() or self._usage_estimated(task_id)),
            },
        }

    def _usage_estimated(self, task_id: str) -> bool:
        budgets = getattr(self, "budgets", None)
        snapshot = budgets.snapshot(task_id) if budgets is not None else None
        return bool((snapshot or {}).get("estimated"))

    def _finish_runtime(self, task_id: str, session: Session,
                        terminal: TerminalState) -> None:
        """Persist the checkpoint *and* the terminal state before the task ends."""
        store = self._runtime_store()
        if store is None:
            return
        working = getattr(self, "working", None)
        task_set = working.get(task_id) if working is not None else None
        try:
            store.save_checkpoint(
                task_id,
                int(time.time() * 1000),
                user_request="",
                constraints=(task_set.pinned_constraints() if task_set is not None else []),
                pending_invocations=list(terminal.unresolved),
            )
            store.finish_task(task_id, terminal.outcome, terminal.stop_reason)
        except RuntimeStoreError:  # pragma: no cover - never break the turn
            LOGGER.warning("failed to persist terminal state for %s", task_id,
                           exc_info=True)
        self._task_outcomes[task_id] = terminal.payload()

    def _record_usage(self, task_id: str, usage: Dict[str, Any], started: float,
                      tool_calls: int, ok: bool) -> None:
        """One line per task in ~/.agent/logs/usage.jsonl (never leaves the machine)."""
        self.usage.record(
            task_id=task_id,
            model=self._task_config().model,
            usage_in=int(usage.get("in") or 0),
            usage_out=int(usage.get("out") or 0),
            tool_calls=tool_calls,
            duration_ms=int((time.monotonic() - started) * 1000),
            ok=ok,
        )

    async def _capture_memories(self, session: Session) -> None:
        """Rule-based candidate extraction; runs after chat/finish, off the chat path."""
        memory = self.memory
        try:
            added = await asyncio.to_thread(memory.capture, session)
        except Exception:  # pragma: no cover - memory capture must never break chat
            LOGGER.exception("memory capture failed for %s", session.session_id)
            return
        if not added:
            return
        LOGGER.info("captured %d pending memories from %s", len(added), session.session_id)
        self._send_notification("memory/pendingChanged", {"count": len(added)})

    def _publish_todos(self, todos: List[Dict[str, str]]) -> None:
        """Push the checklist to the Shell after every todo_write."""
        self._send_notification("chat/todos", {
            "taskId": _current_task.get(),
            "todos": todos,
        })

    def _publish_artifact(self, artifact: Dict[str, Any]) -> None:
        """Push a blackboard deliverable so the Shell can render it live."""
        self._send_notification("chat/artifact", {
            "taskId": _current_task.get(),
            "teamRunId": _current_task.get(),
            "kind": artifact.get("kind") or "note",
            "title": artifact.get("title") or "",
            "authorRole": artifact.get("authorRole") or "",
            "refs": artifact.get("refs") or [],
        })

    # Forward subagent lifecycle events so the Shell can show progress.
    # 转发子代理生命周期事件，供 Shell 展示进度。
    async def _on_subagent_event(self, kind: str, task, report=None) -> None:
        team = self.teams.active_team()
        role = getattr(task, "role", "") or ""
        actor, capability = role, getattr(task, "capability", "") or ""
        if team is not None:
            member = team.member(role)
            if member is not None:
                actor = member.display_name()
                capability = member.normalised_capability()
        payload = {
            "taskId": _current_task.get(),
            "teamRunId": _current_task.get() if team is not None else "",
            "subagentId": task.id,
            "kind": kind,
            "role": role,
            "actor": actor,
            "capability": capability,
            "model": getattr(task, "model", "") or "",
            "goal": task.goal[:200],
        }
        if report is not None:
            payload["ok"] = report.ok
            payload["summary"] = report.summary[:300]
            payload["durationMs"] = getattr(report, "duration_ms", 0)
        self._send_notification("chat/subagent", payload)
        trace = diagnostics.current()
        if trace is not None:
            if kind == "start":
                trace.count("subagents")
        diagnostics.emit("subagent", eventKind=kind, id=task.id, role=role,
                         capability=capability or None,
                         ms=(getattr(report, "duration_ms", 0) if report is not None else None),
                         ok=(report.ok if report is not None else None),
                         summary=(report.summary if report is not None else None))

    async def _invoke_shell_tool(self, call: ToolCall) -> ToolResult:
        tool_def = self.tools.get(call.name)
        permission = tool_def.permission.value if tool_def else Permission.AUTO.value
        task_id = _current_task.get()

        # 1) Contract first: a malformed payload never reaches the Shell, and the
        # error names the field path without echoing the value it carried.
        # 先校验参数：非法载荷不落到 Shell，错误只报字段路径、不回显值。
        if tool_def is not None:
            problems = validate_arguments(tool_def, call.arguments)
            if problems:
                fields = ", ".join("%s(%s)" % (item["path"], item["code"]) for item in problems[:6])
                diagnostics.emit("tool_invalid", tool=call.name, fields=len(problems))
                return ToolResult(
                    tool_call_id=call.id, ok=False, error_code=ErrorCode.INVALID_TOOL_ARGUMENTS,
                    error=("工具参数不合法：%s。请按要求修正参数后重试；本次未执行任何操作。" % fields))

        # 2) Terminal policy: structured request, trust-bound automatic authority.
        # 终端命令走结构化策略，自动权限仅在受信任工作区中存在。
        trust = self._trust()
        if (call.name in PROJECT_READ_TOOLS and trust is not None
                and not trust.can_read_project()):
            # Restricted mode: project source does not go into a prompt.  A Shell
            # that never advertised trust counts as restricted here too.
            # 受限模式：项目源码不进入提示词；未声明信任合约的 Shell 同样按受限处理。
            return ToolResult(
                tool_call_id=call.id, ok=False, error_code=ErrorCode.TRUST_REQUIRED,
                error=("当前工作区处于受限模式（未授予信任），无法读取项目文件。"
                       "请在 IDE 中授予项目信任后重试。"))
        execution: Optional[Dict[str, Any]] = None
        if call.name == "run_command":
            request = CommandRequest.parse(call.arguments)
            decision = self._decide_command(request, task_id)
            if decision is not None:
                if decision.action == DENY:
                    LOGGER.info("refused command: %s", diagnostics.brief(request.text(), 200))
                    return ToolResult(
                        tool_call_id=call.id, ok=False,
                        error_code=ErrorCode.TOOL_PERMISSION_DENIED,
                        error=("已拒绝执行该命令：%s\n"
                               "删除文件请改用 delete_file（逐个确认）；发布、推送与历史重写由人执行。"
                               % (decision.reason or request.display_label())))
                permission = decision.action
                execution = {
                    "mode": request.mode,
                    "executable": decision.executable or request.base_executable(),
                    "args": list(decision.normalized_argv or request.args),
                    "command": request.text(),
                    "cwd": decision.cwd or request.cwd,
                    "env": dict(decision.env),
                    "requestHash": decision.request_hash,
                    "category": decision.category,
                }
        elif call.name in WRITE_TOOL_NAMES and self.teams.active_team() is not None:
            # D-A: an approved checkpoint covers this phase's routine writes only.
            # 预审通过只豁免本阶段的常规写；未预审、跨范围、删除均保持原有确认。
            path = str(call.arguments.get("path") or "")
            if self.teams.should_auto_write(task_id, path):
                permission = Permission.AUTO.value

        if tool_def is None:
            return ToolResult(tool_call_id=call.id, ok=False, error="未知远程工具",
                              error_code=ErrorCode.TOOL_NOT_FOUND)

        # 3) Persist intent *before* crossing the effect boundary, so a crash leaves
        # an uncertain record instead of a silent no-op.
        # 跨界之前先落意图：崩溃后留下“不确定”而不是静默未执行。
        invocation = call.invocation_id or call.id
        store = self._runtime_store()
        if store is not None and task_id:
            try:
                store.record_intent(invocation, task_id, kind_for_tool(call.name),
                                    request_digest=str((execution or {}).get("requestHash") or ""),
                                    agent_id=current_execution.get().agent_id or "main",
                                    approval_digest=str(getattr(decision, "grant_id", "") or "")
                                    if call.name == "run_command" else "")
            except RuntimeStoreError as exc:
                return ToolResult(tool_call_id=call.id, ok=False,
                                  error_code=ErrorCode.RUNTIME_STORE_FAILED,
                                  error="无法记录调用意图，已拒绝执行：%s" % exc)

        payload = {
            "taskId": task_id,
            "toolCallId": call.id,
            "invocationId": invocation,
            "toolName": call.name,
            "params": call.arguments,
            "permission": permission,
        }
        if execution is not None:
            payload["execution"] = execution
        # Label member writes so the Shell can show "来自 全栈工程师" on the card.
        # 成员发起的写带上 actor，Shell 在卡片上标注来源。
        member = subagent_tools.current_member()
        if member:
            team = self.teams.active_team()
            found = team.member(member) if team is not None else None
            payload["member"] = found.display_name() if found is not None else member
        diagnostics.emit("remote_invoke", tool=call.name, call=call.id,
                         invocation=invocation, permission=permission, member=member or None,
                         args=diagnostics.brief(call.arguments), pending=len(self.executions.pending))
        if store is not None and task_id:
            try:
                store.mark_dispatched(invocation)
            except RuntimeStoreError:  # pragma: no cover - defensive
                LOGGER.warning("failed to mark invocation %s dispatched", invocation)
        # Remember the pre-dispatch facts so a later result can be checked against
        # them instead of being taken at face value.
        # 记下派发前的事实，事后结果要能对上它们，而不是照单全收。
        self._note_invocation_intent(invocation, task_id, call, execution)
        return await self.executions.invoke(call, tool_def, payload)

    def _decide_command(self, request: CommandRequest, task_id: str):
        """Policy decision with the current trust and project scope."""
        trust = self._trust()
        trusted = bool(trust is not None and trust.is_trusted())
        allow_auto = bool(trust is not None and trust.can_auto_command())
        grants = getattr(self, "grants", None) or GrantStore(getattr(self, "project_id", ""))
        engine = PolicyEngine(project_root=getattr(self, "project_root", None),
                              project_id=getattr(self, "project_id", ""),
                              grants=grants,
                              legacy_allowlist=self._task_config().command_allowlist)
        return engine.decide(request, trusted=trusted, task_id=task_id, allow_auto=allow_auto)

    # Ask the shell to confirm a sensitive local action (e.g. an MCP tool call).
    # 请求 Shell 确认敏感操作（例如 MCP 工具调用），超时视为拒绝。
    async def _confirm_via_shell(self, server: str, tool: str,
                                 arguments: Dict[str, Any]) -> bool:
        confirm_id = uuid.uuid4().hex[:12]
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending_confirms[confirm_id] = future
        self._send_notification("agent/confirm", {
            "confirmId": confirm_id,
            "taskId": _current_task.get(),
            "kind": "mcp",
            "server": server,
            "tool": tool,
            "args": arguments,
        })
        try:
            with waiting():
                return bool(await asyncio.wait_for(future, timeout=CONFIRM_TIMEOUT))
        except asyncio.TimeoutError:
            # Nobody answered the card: the tool call fails for a reason the user cannot
            # see in the transcript, so put it in the log instead of failing silently.
            # 确认卡无人应答：工具会因为看不到的原因失败，这里把它写进日志。
            LOGGER.warning("MCP confirm timed out after %.0fs: %s.%s",
                           CONFIRM_TIMEOUT, server, tool)
            diagnostics.emit("confirm_timeout", confirmKind="mcp", server=server, tool=tool,
                             timeoutSec=CONFIRM_TIMEOUT)
            return False
        finally:
            self._pending_confirms.pop(confirm_id, None)
            self._send_notification("agent/confirmWithdraw", {
                "confirmId": confirm_id, "taskId": _current_task.get()})

    # One pre-review checkpoint for an implementation phase (decision D-A).
    # The answer reuses agent/confirmResult; a Shell that cannot render it
    # simply times out and the per-edit cards stay in place.
    # 实现阶段的一次预审：应答走 agent/confirmResult；不支持的 Shell 超时后仍逐次确认。
    async def _preapprove_via_shell(self, payload: Dict[str, Any]) -> bool:
        # An older shell would render this as an MCP confirmation card (and answer "MCP" to a
        # plan it cannot show), so without the capability the phase falls back to one
        # confirmation per write instead.
        # 旧 Shell 会把它当成 MCP 确认卡（对着看不到的计划回答「MCP」），因此没声明 team
        # 能力时直接返回 False，退化成逐次确认。
        if "team" not in self._shell_capabilities:
            LOGGER.info("team preapprove skipped: shell did not advertise team")
            return False
        preapprove_id = uuid.uuid4().hex[:12]
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending_confirms[preapprove_id] = future
        self._send_notification("agent/confirm", {
            "confirmId": preapprove_id,
            "taskId": _current_task.get(),
            "kind": "preapprove",
            "preapproveId": preapprove_id,
            "plan": str(payload.get("plan") or ""),
            "firstDiff": str(payload.get("firstDiff") or ""),
            "files": list(payload.get("files") or []),
        })
        try:
            with waiting():
                return bool(await asyncio.wait_for(future, timeout=CONFIRM_TIMEOUT))
        except asyncio.TimeoutError:
            LOGGER.warning("preapprove card timed out after %.0fs", CONFIRM_TIMEOUT)
            diagnostics.emit("confirm_timeout", confirmKind="preapprove",
                             timeoutSec=CONFIRM_TIMEOUT)
            return False
        finally:
            self._pending_confirms.pop(preapprove_id, None)
            self._send_notification("agent/confirmWithdraw", {
                "confirmId": preapprove_id, "taskId": _current_task.get()})

    # Ask the user a question and wait for the answer (the ``ask_user`` tool).
    # Returns None when no Shell can render the card, so the model continues with
    # assumptions instead of waiting for an answer that will never come.
    # 向用户提问并等答复（``ask_user`` 工具）。没有能渲染卡片的 Shell 时返回 None，
    # 让模型带着假设继续，而不是干等一个永远不会来的回答。
    async def _ask_via_shell(self, questions: List[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
        if "ask-user" not in self._shell_capabilities:
            LOGGER.info("ask_user skipped: shell did not advertise ask-user")
            return None
        ask_id = uuid.uuid4().hex[:12]
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending_asks[ask_id] = future
        self._send_notification("ask/user", {
            "askId": ask_id,
            "taskId": _current_task.get(),
            "questions": questions,
        })
        answered = False
        try:
            with waiting():
                reply = await asyncio.wait_for(future, timeout=ASK_TIMEOUT)
            answered = True
            return reply
        except asyncio.TimeoutError:
            LOGGER.warning("ask_user timed out after %.0fs (%d question(s))",
                           ASK_TIMEOUT, len(questions))
            diagnostics.emit("ask_timeout", questions=len(questions),
                             timeoutSec=ASK_TIMEOUT)
            return None
        finally:
            self._pending_asks.pop(ask_id, None)
            if not answered:
                # Cancelled or timed out: tell the Shell to drop the card.
                # 被取消或超时：通知 Shell 收起卡片。
                self._send_notification("ask/withdraw", {
                    "askId": ask_id, "taskId": _current_task.get()})

    def _cancel(self, task_id: Optional[str]) -> None:
        # An empty id is a Shell bookkeeping slip, not "stop everything": the old
        # truthiness check turned "" into a request that killed every running session.
        # 空 id 是 Shell 记错的 taskId，不等于「全部停止」；旧写法会把所有会话一起杀掉。
        if task_id is not None:
            task = self._tasks.get(str(task_id))
            if task is None:
                LOGGER.warning("chat/cancel for unknown task %r (running=%s)",
                               task_id, list(self._tasks))
            else:
                LOGGER.info("cancelling task %s", task_id)
                self.executions.cancel_task(str(task_id))
                if task_id not in self._cancelling_tasks:
                    self._cancelling_tasks.add(task_id)
                    task.cancel()
            return
        LOGGER.warning("chat/cancel without a taskId: cancelling %d task(s)",
                       len(self._tasks))
        for task_id, task in list(self._tasks.items()):
            self.executions.cancel_task(task_id)
            if task_id not in self._cancelling_tasks:
                self._cancelling_tasks.add(task_id)
                task.cancel()
