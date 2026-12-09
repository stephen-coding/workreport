"""Durable runtime records: ``runtime-v1.sqlite``.

Authority split (3.5 design, §4.4):

=============================  ==================================================
Shell change ledger            file-operation identity, snapshots, review
Shell execution journal        command authorization, launch intent, observed exit
**Core runtime store (here)**  task checkpoints, invocation intent, MCP attempts,
                               root usage, terminal outcomes
Session JSON                   conversation presentation — *not* proof of execution
=============================  ==================================================

The store answers three questions after a crash: which tasks were active, which
invocations were dispatched without a proven terminal result, and from which
checkpoint a continuation may rebuild context.  It stores *references* to file
changes, never a competing set of snapshots.

An error before dispatch is a hard ``RUNTIME_STORE_FAILED``: no new effect may
start.  An error after a possible effect keeps the invocation ``unknown`` — the
store is not allowed to guess in either direction.

Python 3.9 compatible.
"""

import json
import logging
import os
import sqlite3
import time
from typing import Any, Dict, List, Optional

LOGGER = logging.getLogger(__name__)

SCHEMA_VERSION = "1"
DEFAULT_RETENTION_DAYS = 14
DEFAULT_QUOTA_BYTES = 128 * 1024 * 1024

STAGE_INTENT = "intent"
STAGE_DISPATCHED = "dispatched"
STAGE_SETTLED = "settled"

# Terminal states an invocation can settle into.  ``unknown`` is deliberately
# *not* terminal: it stays pending recovery and blocks new effectful work.
SETTLED_STATES = frozenset(("succeeded", "failed", "cancelled", "not_executed"))
UNKNOWN_STATE = "unknown"

KIND_READ = "read"
KIND_FILE_EDIT = "file_edit"
KIND_COMMAND = "command"
KIND_MCP = "mcp"

TASK_ACTIVE = "active"
TASK_INTERRUPTED = "interrupted"
TASK_FINISHED = "finished"


class RuntimeStoreError(Exception):
    """Persistence failure; the caller must refuse new effects."""

    code = "RUNTIME_STORE_FAILED"


SCHEMA = """
CREATE TABLE IF NOT EXISTS schema_meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS tasks (
  task_id TEXT PRIMARY KEY,
  parent_id TEXT NOT NULL DEFAULT '',
  continuation_of TEXT NOT NULL DEFAULT '',
  project_id TEXT NOT NULL DEFAULT '',
  session_id TEXT NOT NULL DEFAULT '',
  state TEXT NOT NULL DEFAULT 'active',
  outcome TEXT NOT NULL DEFAULT '',
  stop_reason TEXT NOT NULL DEFAULT '',
  checkpoint_seq INTEGER NOT NULL DEFAULT 0,
  config_digest TEXT NOT NULL DEFAULT '',
  trust_epoch INTEGER NOT NULL DEFAULT 0,
  created_at REAL NOT NULL,
  updated_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_tasks_state ON tasks(state, updated_at);
CREATE TABLE IF NOT EXISTS invocations (
  invocation_id TEXT PRIMARY KEY,
  task_id TEXT NOT NULL,
  agent_id TEXT NOT NULL DEFAULT 'main',
  kind TEXT NOT NULL,
  request_digest TEXT NOT NULL DEFAULT '',
  stage TEXT NOT NULL DEFAULT 'intent',
  result_state TEXT NOT NULL DEFAULT '',
  change_refs TEXT NOT NULL DEFAULT '[]',
  approval_digest TEXT NOT NULL DEFAULT '',
  created_at REAL NOT NULL,
  updated_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_invocations_task ON invocations(task_id, stage);
CREATE INDEX IF NOT EXISTS idx_invocations_state ON invocations(result_state);
CREATE TABLE IF NOT EXISTS checkpoints (
  task_id TEXT NOT NULL,
  seq INTEGER NOT NULL,
  user_request TEXT NOT NULL DEFAULT '',
  constraints TEXT NOT NULL DEFAULT '[]',
  transcript TEXT NOT NULL DEFAULT '{}',
  todos_ref TEXT NOT NULL DEFAULT '',
  artifacts_ref TEXT NOT NULL DEFAULT '',
  pending_invocations TEXT NOT NULL DEFAULT '[]',
  created_at REAL NOT NULL,
  PRIMARY KEY (task_id, seq)
);
CREATE TABLE IF NOT EXISTS llm_requests (
  request_id TEXT PRIMARY KEY,
  task_id TEXT NOT NULL,
  agent_id TEXT NOT NULL DEFAULT 'main',
  reserved_in INTEGER NOT NULL DEFAULT 0,
  reserved_out INTEGER NOT NULL DEFAULT 0,
  reported_in INTEGER NOT NULL DEFAULT 0,
  reported_out INTEGER NOT NULL DEFAULT 0,
  state TEXT NOT NULL DEFAULT 'reserved',
  created_at REAL NOT NULL,
  updated_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_llm_requests_task ON llm_requests(task_id);
CREATE TABLE IF NOT EXISTS verification_records (
  verification_id TEXT PRIMARY KEY,
  task_id TEXT NOT NULL DEFAULT '',
  invocation_id TEXT NOT NULL DEFAULT '',
  profile_id TEXT NOT NULL DEFAULT '',
  command_digest TEXT NOT NULL DEFAULT '',
  label TEXT NOT NULL DEFAULT '',
  scope TEXT NOT NULL DEFAULT '',
  manifest_digest TEXT NOT NULL DEFAULT '',
  workspace_revision TEXT NOT NULL DEFAULT '',
  dirty INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'inconclusive',
  invalidation TEXT NOT NULL DEFAULT '',
  exit_code INTEGER,
  started_at REAL NOT NULL,
  ended_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_verification_task ON verification_records(task_id, ended_at);
"""


class RuntimeStore:
    def __init__(self, directory: str, project_id: str = "",
                 retention_days: int = DEFAULT_RETENTION_DAYS,
                 quota_bytes: int = DEFAULT_QUOTA_BYTES) -> None:
        self.directory = directory
        self.project_id = project_id
        self.retention_days = max(1, int(retention_days))
        self.quota_bytes = max(1024 * 1024, int(quota_bytes))
        self.path = os.path.join(directory, "runtime-v1.sqlite")
        try:
            os.makedirs(directory, exist_ok=True)
            self._init_schema()
        except (OSError, sqlite3.Error) as exc:
            raise RuntimeStoreError("无法初始化运行时记录：%s" % exc)

    # ------------------------------------------------------------- plumbing

    def _connect(self) -> sqlite3.Connection:
        connection = sqlite3.connect(self.path, timeout=10.0, isolation_level=None)
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA journal_mode=WAL")
        connection.execute("PRAGMA synchronous=FULL")
        connection.execute("PRAGMA foreign_keys=ON")
        return connection

    def _init_schema(self) -> None:
        with self._connect() as connection:
            connection.executescript(SCHEMA)
            row = connection.execute(
                "SELECT value FROM schema_meta WHERE key = 'schema_version'").fetchone()
            if row is None:
                connection.execute(
                    "INSERT INTO schema_meta(key, value) VALUES('schema_version', ?)",
                    (SCHEMA_VERSION,))
            elif str(row["value"]) != SCHEMA_VERSION:
                # A newer store must not be mutated by an older Core: refuse,
                # the shell then keeps mutations blocked with an actionable error.
                raise sqlite3.Error("unsupported runtime schema %s" % row["value"])

    def schema_version(self) -> str:
        with self._connect() as connection:
            row = connection.execute(
                "SELECT value FROM schema_meta WHERE key = 'schema_version'").fetchone()
        return str(row["value"]) if row is not None else ""

    # ---------------------------------------------------------------- tasks

    def begin_task(self, task_id: str, session_id: str, user_request: str = "",
                   config_digest: str = "", trust_epoch: int = 0,
                   parent_id: str = "", continuation_of: str = "") -> None:
        """Persist the task *before* acknowledging acceptance."""
        now = time.time()
        try:
            with self._connect() as connection:
                connection.execute(
                    "INSERT OR REPLACE INTO tasks(task_id, parent_id, continuation_of, "
                    "project_id, session_id, state, created_at, updated_at, "
                    "config_digest, trust_epoch) "
                    "VALUES(?,?,?,?,?,'active',?,?,?,?)",
                    (task_id, parent_id, continuation_of, self.project_id, session_id,
                     now, now, config_digest, int(trust_epoch)))
                connection.execute(
                    "INSERT OR REPLACE INTO checkpoints(task_id, seq, user_request, created_at) "
                    "VALUES(?,?,?,?)", (task_id, 0, (user_request or "")[:4000], now))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录任务开始：%s" % exc)

    def finish_task(self, task_id: str, outcome: str, stop_reason: str) -> None:
        try:
            with self._connect() as connection:
                connection.execute(
                    "UPDATE tasks SET state='finished', outcome=?, stop_reason=?, updated_at=? "
                    "WHERE task_id=?",
                    (outcome, stop_reason, time.time(), task_id))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录任务结束：%s" % exc)

    def mark_interrupted(self, task_id: str, stop_reason: str = "process_lost") -> None:
        try:
            with self._connect() as connection:
                connection.execute(
                    "UPDATE tasks SET state='interrupted', outcome='interrupted', "
                    "stop_reason=?, updated_at=? WHERE task_id=? AND state='active'",
                    (stop_reason, time.time(), task_id))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录任务中断：%s" % exc)

    def task(self, task_id: str) -> Optional[Dict[str, Any]]:
        try:
            with self._connect() as connection:
                row = connection.execute(
                    "SELECT * FROM tasks WHERE task_id=?", (task_id,)).fetchone()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取任务：%s" % exc)
        return dict(row) if row is not None else None

    def active_tasks(self) -> List[Dict[str, Any]]:
        try:
            with self._connect() as connection:
                rows = connection.execute(
                    "SELECT * FROM tasks WHERE state='active' ORDER BY updated_at DESC").fetchall()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取活跃任务：%s" % exc)
        return [dict(row) for row in rows]

    def interrupted_tasks(self) -> List[Dict[str, Any]]:
        try:
            with self._connect() as connection:
                rows = connection.execute(
                    "SELECT * FROM tasks WHERE state='interrupted' "
                    "ORDER BY updated_at DESC LIMIT 50").fetchall()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取中断任务：%s" % exc)
        return [dict(row) for row in rows]

    def recover_after_restart(self) -> List[Dict[str, Any]]:
        """Every task left ``active`` by a previous process is now interrupted.

        The old implementation returned a normal result that looked successful.
        A restart cannot prove completion, so the honest state is ``interrupted``
        and the Shell offers Inspect / Reconcile / Continue.
        """
        active = self.active_tasks()
        for item in active:
            self.mark_interrupted(str(item["task_id"]))
        return active

    # ---------------------------------------------------------- invocations

    def record_intent(self, invocation_id: str, task_id: str, kind: str,
                      request_digest: str = "", agent_id: str = "main",
                      approval_digest: str = "") -> None:
        """Persist intent *before* crossing the effect boundary."""
        now = time.time()
        try:
            with self._connect() as connection:
                connection.execute(
                    "INSERT OR REPLACE INTO invocations(invocation_id, task_id, agent_id, kind, "
                    "request_digest, stage, result_state, change_refs, approval_digest, "
                    "created_at, updated_at) "
                    "VALUES(?,?,?,?,?,'intent','','[]',?,?,?)",
                    (invocation_id, task_id, agent_id or "main", kind, request_digest,
                     approval_digest, now, now))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录调用意图：%s" % exc)

    def mark_dispatched(self, invocation_id: str) -> None:
        """Intent crossed the boundary: from here on a crash means ``unknown``."""
        try:
            with self._connect() as connection:
                connection.execute(
                    "UPDATE invocations SET stage='dispatched', updated_at=? "
                    "WHERE invocation_id=? AND stage='intent'",
                    (time.time(), invocation_id))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录调用派发：%s" % exc)

    def settle_invocation(self, invocation_id: str, state: str,
                          change_refs: Optional[List[str]] = None) -> None:
        if state not in SETTLED_STATES and state != UNKNOWN_STATE:
            raise RuntimeStoreError("非法调用终态：%s" % state)
        try:
            with self._connect() as connection:
                connection.execute(
                    "UPDATE invocations SET stage='settled', result_state=?, change_refs=?, "
                    "updated_at=? WHERE invocation_id=?",
                    (state, json.dumps(list(change_refs or [])), time.time(), invocation_id))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录调用结果：%s" % exc)

    def invocation(self, invocation_id: str) -> Optional[Dict[str, Any]]:
        try:
            with self._connect() as connection:
                row = connection.execute(
                    "SELECT * FROM invocations WHERE invocation_id=?",
                    (invocation_id,)).fetchone()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取调用：%s" % exc)
        if row is None:
            return None
        data = dict(row)
        try:
            data["change_refs"] = json.loads(data.get("change_refs") or "[]")
        except ValueError:
            data["change_refs"] = []
        return data

    def unresolved_invocations(self, task_id: str = "") -> List[Dict[str, Any]]:
        """Intents with no proven terminal result — never assumed to have failed.

        An intent that never reached ``dispatched`` is still uncertain: the crash
        may have happened between the write and the send.
        """
        query = ("SELECT * FROM invocations WHERE (stage != 'settled' OR result_state='unknown')")
        params: List[Any] = []
        if task_id:
            query += " AND task_id=?"
            params.append(task_id)
        query += " ORDER BY created_at DESC LIMIT 200"
        try:
            with self._connect() as connection:
                rows = connection.execute(query, params).fetchall()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取待核对调用：%s" % exc)
        return [dict(row) for row in rows]

    def pending_invocation_ids(self, task_id: str) -> List[str]:
        return [str(item["invocation_id"]) for item in self.unresolved_invocations(task_id)]

    def unresolved_for_session(self, session_id: str) -> List[Dict[str, Any]]:
        """Attempts owned by a conversation that still lack a proven result."""
        if not session_id:
            return []
        try:
            with self._connect() as connection:
                rows = connection.execute(
                    "SELECT i.* FROM invocations i JOIN tasks t ON t.task_id = i.task_id "
                    "WHERE t.session_id=? AND (i.stage != 'settled' OR i.result_state='unknown') "
                    "ORDER BY i.created_at DESC LIMIT 200", (session_id,)).fetchall()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取会话的待核对调用：%s" % exc)
        return [dict(row) for row in rows]

    def forget_session(self, session_id: str) -> int:
        """Delete a conversation's *resolved* runtime rows.

        Unresolved attempts are deliberately kept: they are the evidence a user
        needs after an interruption, and deleting them would turn "unknown" into
        a silent "never happened".
        """
        if not session_id:
            return 0
        try:
            with self._connect() as connection:
                task_ids = [str(row["task_id"]) for row in connection.execute(
                    "SELECT task_id FROM tasks WHERE session_id=?", (session_id,)).fetchall()]
                if not task_ids:
                    return 0
                blocked = {str(row["task_id"]) for row in connection.execute(
                    "SELECT DISTINCT task_id FROM invocations "
                    "WHERE stage != 'settled' OR result_state='unknown'").fetchall()}
                removable = [task_id for task_id in task_ids if task_id not in blocked]
                for task_id in removable:
                    for table in ("invocations", "checkpoints", "verification_records",
                                  "llm_requests", "tasks"):
                        connection.execute(
                            "DELETE FROM %s WHERE task_id=?" % table, (task_id,))
                return len(removable)
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法清理会话的运行时记录：%s" % exc)

    # ----------------------------------------------------------- checkpoints

    def save_checkpoint(self, task_id: str, seq: int, user_request: str = "",
                        constraints: Optional[List[str]] = None,
                        transcript: Optional[Dict[str, Any]] = None,
                        todos_ref: str = "", artifacts_ref: str = "",
                        pending_invocations: Optional[List[str]] = None) -> None:
        try:
            with self._connect() as connection:
                connection.execute(
                    "INSERT OR REPLACE INTO checkpoints(task_id, seq, user_request, constraints, "
                    "transcript, todos_ref, artifacts_ref, pending_invocations, created_at) "
                    "VALUES(?,?,?,?,?,?,?,?,?)",
                    (task_id, int(seq), (user_request or "")[:4000],
                     json.dumps(list(constraints or [])),
                     json.dumps(transcript or {}), todos_ref, artifacts_ref,
                     json.dumps(list(pending_invocations or [])), time.time()))
                connection.execute(
                    "UPDATE tasks SET checkpoint_seq=MAX(checkpoint_seq, ?), updated_at=? "
                    "WHERE task_id=?", (int(seq), time.time(), task_id))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录检查点：%s" % exc)

    def latest_checkpoint(self, task_id: str) -> Optional[Dict[str, Any]]:
        try:
            with self._connect() as connection:
                row = connection.execute(
                    "SELECT * FROM checkpoints WHERE task_id=? ORDER BY seq DESC LIMIT 1",
                    (task_id,)).fetchone()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取检查点：%s" % exc)
        if row is None:
            return None
        data = dict(row)
        for key, fallback in (("constraints", []), ("transcript", {}),
                              ("pending_invocations", [])):
            try:
                data[key] = json.loads(data.get(key) or json.dumps(fallback))
            except ValueError:
                data[key] = fallback
        return data

    # --------------------------------------------------------------- usage

    def reserve_request(self, request_id: str, task_id: str, estimated_in: int,
                        requested_out: int, agent_id: str = "main") -> None:
        now = time.time()
        try:
            with self._connect() as connection:
                connection.execute(
                    "INSERT OR REPLACE INTO llm_requests(request_id, task_id, agent_id, "
                    "reserved_in, reserved_out, reported_in, reported_out, state, "
                    "created_at, updated_at) VALUES(?,?,?,?,?,0,0,'reserved',?,?)",
                    (request_id, task_id, agent_id or "main", int(estimated_in),
                     int(requested_out), now, now))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法预留用量：%s" % exc)

    def settle_request(self, request_id: str, reported_in: int, reported_out: int) -> None:
        try:
            with self._connect() as connection:
                connection.execute(
                    "UPDATE llm_requests SET reported_in=?, reported_out=?, state='settled', "
                    "updated_at=? WHERE request_id=? AND state='reserved'",
                    (int(reported_in), int(reported_out), time.time(), request_id))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法结算用量：%s" % exc)

    def release_request(self, request_id: str) -> None:
        try:
            with self._connect() as connection:
                connection.execute(
                    "UPDATE llm_requests SET state='released', updated_at=? "
                    "WHERE request_id=? AND state='reserved'", (time.time(), request_id))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法释放预留：%s" % exc)

    def usage_totals(self, task_id: str) -> Dict[str, Any]:
        """Reserved + reported usage for one root task; child totals are included."""
        try:
            with self._connect() as connection:
                rows = connection.execute(
                    "SELECT state, reserved_in, reserved_out, reported_in, reported_out "
                    "FROM llm_requests WHERE task_id=?", (task_id,)).fetchall()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取用量：%s" % exc)
        reported_in = reported_out = 0
        reserved_in = reserved_out = 0
        estimated = False
        for row in rows:
            reported_in += int(row["reported_in"] or 0)
            reported_out += int(row["reported_out"] or 0)
            if row["state"] == "reserved":
                # Uncertain delivery keeps its reservation visible instead of
                # looking free.
                reserved_in += int(row["reserved_in"] or 0)
                reserved_out += int(row["reserved_out"] or 0)
                estimated = True
        return {
            "reportedIn": reported_in,
            "reportedOut": reported_out,
            "reservedIn": reserved_in,
            "reservedOut": reserved_out,
            "total": reported_in + reported_out,
            "estimated": estimated,
        }

    # -------------------------------------------------- verifications/quota

    def record_verification(self, record: Dict[str, Any]) -> None:
        try:
            with self._connect() as connection:
                connection.execute(
                    "INSERT OR REPLACE INTO verification_records(verification_id, task_id, "
                    "invocation_id, profile_id, command_digest, label, scope, manifest_digest, "
                    "workspace_revision, dirty, status, invalidation, exit_code, "
                    "started_at, ended_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (record.get("verificationId"), record.get("taskId") or "",
                     record.get("invocationId") or "", record.get("profileId") or "",
                     record.get("commandDigest") or "", record.get("label") or "",
                     record.get("scope") or "", record.get("manifestDigest") or "",
                     record.get("workspaceRevision") or "",
                     1 if record.get("dirty") else 0, record.get("status") or "inconclusive",
                     record.get("invalidation") or "", record.get("exitCode"),
                     float(record.get("startedAt") or time.time()),
                     float(record.get("endedAt") or time.time())))
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法记录验证结果：%s" % exc)

    def verification(self, verification_id: str) -> Optional[Dict[str, Any]]:
        try:
            with self._connect() as connection:
                row = connection.execute(
                    "SELECT * FROM verification_records WHERE verification_id=?",
                    (verification_id,)).fetchone()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取验证结果：%s" % exc)
        return dict(row) if row is not None else None

    def verifications_for(self, task_id: str) -> List[Dict[str, Any]]:
        try:
            with self._connect() as connection:
                # ``row_id`` is exposed because records written inside one clock
                # tick share ``ended_at``; only insertion order tells them apart.
                rows = connection.execute(
                    "SELECT rowid AS row_id, * FROM verification_records WHERE task_id=? "
                    "ORDER BY ended_at DESC, rowid DESC",
                    (task_id,)).fetchall()
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法读取验证结果：%s" % exc)
        return [dict(row) for row in rows]

    def invalidate_verifications(self, reason: str, task_id: str = "") -> int:
        query = "UPDATE verification_records SET status='stale', invalidation=? WHERE status='passed'"
        params: List[Any] = [reason]
        if task_id:
            query += " AND task_id=?"
            params.append(task_id)
        try:
            with self._connect() as connection:
                cursor = connection.execute(query, params)
                return int(cursor.rowcount or 0)
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法失效验证结果：%s" % exc)

    def size_bytes(self) -> int:
        total = 0
        for suffix in ("", "-wal", "-shm"):
            try:
                total += os.path.getsize(self.path + suffix)
            except OSError:
                continue
        return total

    def ensure_capacity(self) -> None:
        """Refuse new effectful work when the quota cannot be met safely."""
        if self.size_bytes() <= self.quota_bytes:
            return
        self.prune()
        if self.size_bytes() > self.quota_bytes:
            raise RuntimeStoreError(
                "运行时记录已超出配额（%d MiB）；请先核对未决操作或清理旧记录。"
                % (self.quota_bytes // (1024 * 1024)))

    def prune(self) -> int:
        """Drop resolved metadata older than the retention window.

        Unresolved attempts and active checkpoints are never evicted — they are
        exactly the evidence a user needs after an interruption.
        """
        cutoff = time.time() - self.retention_days * 86400
        removed = 0
        try:
            with self._connect() as connection:
                cursor = connection.execute(
                    "DELETE FROM invocations WHERE stage='settled' AND result_state != 'unknown' "
                    "AND updated_at < ?", (cutoff,))
                removed += int(cursor.rowcount or 0)
                connection.execute(
                    "DELETE FROM tasks WHERE state='finished' AND updated_at < ?", (cutoff,))
                connection.execute(
                    "DELETE FROM llm_requests WHERE updated_at < ?", (cutoff,))
                connection.execute(
                    "DELETE FROM verification_records WHERE ended_at < ?", (cutoff,))
                connection.execute(
                    "DELETE FROM checkpoints WHERE task_id NOT IN (SELECT task_id FROM tasks)")
                connection.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        except sqlite3.Error as exc:
            LOGGER.warning("runtime store prune failed: %s", exc)
        return removed

    def counts(self) -> Dict[str, int]:
        try:
            with self._connect() as connection:
                def _count(sql: str) -> int:
                    row = connection.execute(sql).fetchone()
                    return int(row[0] or 0) if row is not None else 0
                return {
                    "tasks": _count("SELECT COUNT(*) FROM tasks"),
                    "active": _count("SELECT COUNT(*) FROM tasks WHERE state='active'"),
                    "interrupted": _count("SELECT COUNT(*) FROM tasks WHERE state='interrupted'"),
                    "unresolved": _count(
                        "SELECT COUNT(*) FROM invocations WHERE stage != 'settled' "
                        "OR result_state='unknown'"),
                    "verifications": _count("SELECT COUNT(*) FROM verification_records"),
                    "bytes": self.size_bytes(),
                }
        except sqlite3.Error as exc:
            raise RuntimeStoreError("无法统计运行时记录：%s" % exc)


def kind_for_tool(tool_name: str) -> str:
    """Invocation kind used by the runtime store and the recovery reconciler."""
    if tool_name in ("run_command",):
        return KIND_COMMAND
    if tool_name in ("write_file", "edit_file", "delete_file", "revert_file"):
        return KIND_FILE_EDIT
    if tool_name.startswith("mcp__") or "__" in tool_name and tool_name.split("__")[0] == "mcp":
        return KIND_MCP
    return KIND_READ


__all__ = [
    "DEFAULT_QUOTA_BYTES", "DEFAULT_RETENTION_DAYS", "KIND_COMMAND", "KIND_FILE_EDIT",
    "KIND_MCP", "KIND_READ", "RuntimeStore", "RuntimeStoreError", "SCHEMA_VERSION",
    "SETTLED_STATES", "STAGE_DISPATCHED", "STAGE_INTENT", "STAGE_SETTLED",
    "TASK_ACTIVE", "TASK_FINISHED", "TASK_INTERRUPTED", "UNKNOWN_STATE", "kind_for_tool",
]
