"""Verification records: what was actually executed, on which inputs.

Three completion dimensions stay independent (3.7 design, §6.1):

1. runtime outcome — completed / partial / failed / cancelled / interrupted;
2. verification    — unverified / passed / failed / stale / inconclusive;
3. human review    — none / pending / kept / undone / mixed.

A stopped stream is not verification.  Passing tests do not Keep edits.  Kept
edits do not imply passing tests.

Only a *trusted shell execution adapter* creates a factual record; Core may
propose a profile but only host approval authorises execution, and project files
cannot self-approve.  Zero exit code proves the named command exited successfully
— it does not prove test discovery, coverage, or that every acceptance criterion
was met, so test counts are reported only when a validated artifact supports them.

Any change to the input manifest (manual edit, AI edit, Undo, configuration
change, dirty relevant buffer) makes earlier evidence stale.  A check against
disk while relevant unsaved buffers differ cannot be labelled current/passed.

Python 3.9 compatible.
"""

import hashlib
import logging
import os
import re
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Dict, Iterable, List, Optional, Tuple

LOGGER = logging.getLogger(__name__)

UNVERIFIED = "unverified"
PASSED = "passed"
FAILED = "failed"
STALE = "stale"
INCONCLUSIVE = "inconclusive"
VALID_STATUSES = frozenset((UNVERIFIED, PASSED, FAILED, STALE, INCONCLUSIVE))

MODE_SUGGEST = "suggest"
MODE_RUN_APPROVED = "run_approved"
MODE_OFF = "off"
VALID_MODES = frozenset((MODE_SUGGEST, MODE_RUN_APPROVED, MODE_OFF))

# Files that are part of "did the inputs change?" even though they are not source.
_MANIFEST_NAMES = (
    "pom.xml", "build.gradle", "build.gradle.kts", "package.json",
    "package-lock.json", "pyproject.toml", "Cargo.toml", "Cargo.lock",
    "go.mod", "go.sum", "pytest.ini", "tox.ini", "setup.cfg", "Makefile",
)

_SKIP_DIRS = frozenset((".git", ".idea", ".venv", "node_modules", "target",
                        "build", "dist", "out", "__pycache__", ".gradle"))


@dataclass
class VerificationProfile:
    """A host-approved check.  Core may propose one; only the host authorises it."""

    profile_id: str
    executable: str
    args: List[str] = field(default_factory=list)
    cwd: str = "."
    scope: List[str] = field(default_factory=list)
    config_paths: List[str] = field(default_factory=list)
    allowed_outputs: List[str] = field(default_factory=list)
    timeout_sec: float = 300.0
    label: str = ""

    @classmethod
    def parse(cls, payload: Dict[str, Any]) -> Optional["VerificationProfile"]:
        if not isinstance(payload, dict):
            return None
        profile_id = str(payload.get("profileId") or payload.get("id") or "").strip()
        executable = str(payload.get("executable") or "").strip()
        if not profile_id or not executable:
            return None
        args = payload.get("args")
        scope = payload.get("scope")
        outputs = payload.get("allowedOutputs") or payload.get("allowed_outputs")
        return cls(
            profile_id=profile_id,
            executable=executable,
            args=[str(item) for item in args] if isinstance(args, list) else [],
            cwd=str(payload.get("cwd") or "."),
            scope=[str(item) for item in scope] if isinstance(scope, list) else [],
            config_paths=[str(item) for item in (payload.get("configPaths") or [])
                          if isinstance(item, str)],
            allowed_outputs=[str(item) for item in outputs] if isinstance(outputs, list) else [],
            timeout_sec=_float(payload.get("timeoutSec"), 300.0),
            label=str(payload.get("label") or profile_id),
        )

    def display(self) -> str:
        return " ".join([self.executable] + self.args)[:120]


def _float(value: Any, fallback: float) -> float:
    try:
        return float(value)
    except (TypeError, ValueError):
        return fallback


def input_manifest(project_root: Optional[str], scope: Optional[Iterable[str]] = None,
                   limit_files: int = 20000) -> str:
    """Digest of the eligible inputs a check claims to cover.

    Cheap on purpose: paths, sizes and mtimes, not file contents.  It detects the
    changes that matter for evidence freshness (new/removed/modified inputs)
    without re-reading a whole checkout on every edit.
    """
    if not project_root or not os.path.isdir(project_root):
        return ""
    patterns = [re.compile(glob_to_regex(item)) for item in (scope or []) if item]
    entries: List[str] = []
    count = 0
    for current, dirs, files in os.walk(project_root):
        dirs[:] = [d for d in dirs if d not in _SKIP_DIRS]
        relative_dir = os.path.relpath(current, project_root).replace("\\", "/")
        for name in files:
            relative = name if relative_dir == "." else relative_dir + "/" + name
            if patterns and not any(pattern.match(relative) for pattern in patterns):
                continue
            path = os.path.join(current, name)
            try:
                stat = os.stat(path)
            except OSError:
                continue
            entries.append("%s|%d|%d" % (relative, stat.st_size, int(stat.st_mtime)))
            count += 1
            if count >= limit_files:
                break
        if count >= limit_files:
            break
    entries.sort()
    digest = hashlib.sha256("\n".join(entries).encode("utf-8", "ignore")).hexdigest()
    return digest[:16]


def glob_to_regex(pattern: str) -> str:
    """Translate the small glob subset used by verification scopes."""
    escaped = re.escape(pattern.replace("\\", "/"))
    escaped = escaped.replace(r"\*\*/", "(?:.*/)?").replace(r"\*\*", ".*")
    escaped = escaped.replace(r"\*", "[^/]*").replace(r"\?", "[^/]")
    return "^" + escaped + "$"


def command_digest(profile: VerificationProfile) -> str:
    text = "|".join([profile.executable] + profile.args)
    return hashlib.sha256(text.encode("utf-8", "ignore")).hexdigest()[:16]


def _attempt_key(record: Dict[str, Any], index: int) -> Tuple[float, int]:
    """Order two records of one profile; insertion order breaks clock ties.

    Windows timers can report the same ``time.time()`` for two records written
    inside one tick, which would make a rerun look older than the run it just
    replaced.  The store's row id (or, for fakes, the position) settles it.
    """
    stamp = 0.0
    for key in ("endedAt", "startedAt"):
        try:
            value = float(record.get(key) or 0)
        except (TypeError, ValueError):
            continue
        if value:
            stamp = value
            break
    try:
        order = int(record.get("row_id") or 0)
    except (TypeError, ValueError):
        order = 0
    return stamp, order or index


class VerificationService:
    """Builds factual records and answers "what is the verification state?"."""

    def __init__(self, store: Optional[Any] = None,
                 project_root: Optional[str] = None) -> None:
        self.store = store
        self.project_root = project_root

    # ---------------------------------------------------------------- profiles

    @staticmethod
    def profiles(payload: Optional[List[Dict[str, Any]]]) -> Dict[str, VerificationProfile]:
        result: Dict[str, VerificationProfile] = {}
        for item in payload or []:
            profile = VerificationProfile.parse(item)
            if profile is not None:
                result[profile.profile_id] = profile
        return result

    @staticmethod
    def mode(value: Any) -> str:
        text = str(value or MODE_SUGGEST).strip().lower()
        return text if text in VALID_MODES else MODE_SUGGEST

    def suggest(self, mode: str, profiles: Dict[str, VerificationProfile]) -> Dict[str, Any]:
        """What the UI should offer before any check ran.

        ``off`` permits handoff with verification explicitly unverified; normal
        question/report requests never start a build/test workflow.
        """
        mode = self.mode(mode)
        if mode == MODE_OFF:
            return {"mode": mode, "verification": UNVERIFIED,
                    "suggestion": None, "reason": "验证已关闭：交付时明确标注未验证。"}
        if not profiles:
            return {"mode": mode, "verification": UNVERIFIED, "suggestion": None,
                    "reason": "没有已批准的验证档案，无法声称已验证。"}
        candidate = next(iter(profiles.values()))
        return {"mode": mode, "verification": UNVERIFIED,
                "suggestion": {"profileId": candidate.profile_id,
                               "label": candidate.label,
                               "command": candidate.display()},
                "reason": "需要宿主批准后才能执行该检查。"}

    # ----------------------------------------------------------------- records

    def record(self, task_id: str, profile: VerificationProfile, exit_code: Optional[int],
               invocation_id: str = "", started_at: Optional[float] = None,
               ended_at: Optional[float] = None, workspace_revision: str = "",
               dirty: bool = False, manifest_before: str = "",
               manifest_after: str = "", status: str = "") -> Dict[str, Any]:
        """Create one factual record.  ``status`` is derived when omitted."""
        if not status:
            if exit_code is None:
                status = INCONCLUSIVE
            else:
                status = PASSED if int(exit_code) == 0 else FAILED
        if status not in VALID_STATUSES:
            status = INCONCLUSIVE
        body = {
            "verificationId": uuid.uuid4().hex[:12],
            "taskId": task_id or "",
            "invocationId": invocation_id or "",
            "profileId": profile.profile_id,
            "commandDigest": command_digest(profile),
            "label": profile.display(),
            "scope": ",".join(profile.scope)[:200],
            "manifestDigest": manifest_after or manifest_before,
            "workspaceRevision": workspace_revision or "",
            "dirty": bool(dirty),
            "status": status,
            "exitCode": exit_code,
            "startedAt": float(started_at or time.time()),
            "endedAt": float(ended_at or time.time()),
            "invalidation": "",
        }
        if dirty and status == PASSED:
            # A check against disk while relevant buffers differ cannot be
            # labelled current for the editor state.
            body["status"] = INCONCLUSIVE
            body["invalidation"] = "dirty-buffer"
        if manifest_before and body["manifestDigest"] and manifest_before != body["manifestDigest"]:
            body["status"] = STALE
            body["invalidation"] = "inputs-changed-during-check"
        if self.store is not None:
            try:
                self.store.record_verification(body)
            except Exception:  # pragma: no cover - store reports its own errors
                LOGGER.debug("runtime store verification write failed", exc_info=True)
        return body

    # ------------------------------------------------------------------ status

    def status_for(self, task_id: str) -> str:
        """Aggregate the current attempt of every profile; all of them must pass.

        A green ``unit`` run says nothing about a red ``integration`` one, so
        "some check passed" is not "the task is verified".  Records arrive
        newest first, so the first one seen per profile is its current attempt;
        a rerun replaces the older outcome instead of being added to it.
        """
        if self.store is None:
            return UNVERIFIED
        try:
            records = self.store.verifications_for(task_id)
        except Exception:  # pragma: no cover
            return INCONCLUSIVE
        if not records:
            return UNVERIFIED
        current: Dict[str, Dict[str, Any]] = {}
        seen_at: Dict[str, Tuple[float, int]] = {}
        for index, record in enumerate(records):
            profile_id = str(record.get("profileId") or "")
            key = _attempt_key(record, index)
            if profile_id in seen_at and key <= seen_at[profile_id]:
                continue
            seen_at[profile_id] = key
            current[profile_id] = record
        statuses = [str(record.get("status") or "") for record in current.values()]
        if FAILED in statuses:
            return FAILED
        if STALE in statuses:
            return STALE
        if any(status != PASSED for status in statuses):
            # inconclusive / unexecuted / missing evidence never upgrades to passed.
            # 待定、未执行或证据缺失都不能升级为通过。
            return INCONCLUSIVE
        return PASSED

    def invalidate(self, reason: str, task_id: str = "") -> int:
        """Manual edits, Undo, config changes and dirty buffers call this."""
        if self.store is None:
            return 0
        try:
            return int(self.store.invalidate_verifications(reason, task_id))
        except Exception:  # pragma: no cover
            return 0

    # ------------------------------------------------------------------ repair

    @staticmethod
    def repair_allowed(cycles: int, mode: str, grant_active: bool) -> bool:
        """At most two repair cycles, inside the original scope and permissions."""
        return mode != MODE_OFF and grant_active and cycles < 2


__all__ = [
    "FAILED", "INCONCLUSIVE", "MODE_OFF", "MODE_RUN_APPROVED", "MODE_SUGGEST",
    "PASSED", "STALE", "UNVERIFIED", "VALID_MODES", "VALID_STATUSES",
    "VerificationProfile", "VerificationService", "command_digest", "glob_to_regex",
    "input_manifest",
]
