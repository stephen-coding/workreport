"""Deterministic task working set (3.6 design, §5.5).

The working set is what a task is *actually* holding on to, kept outside the
model's own prose:

* user constraints and explicit decisions,
* the active checklist,
* files the turn changed (with their review origin),
* evidence IDs already retrieved,
* invocations whose outcome is still unresolved.

Two rules make it trustworthy:

1. Only **user**-sourced constraints are pinned into the prompt budget; a
   model-written summary is advisory text, never a permission, never accepted
   long-term memory.
2. Every entry is bounded and de-duplicated, so a runaway loop cannot grow the
   prompt without bound.

Query text and retrieved content stay untrusted task data.

Python 3.9 compatible.
"""

import logging
from dataclasses import dataclass, field
from typing import Any, Dict, Iterable, List, Optional

LOGGER = logging.getLogger(__name__)

SOURCE_USER = "user"
SOURCE_MODEL = "model"

MAX_CONSTRAINTS = 24
MAX_TODOS = 40
MAX_CHANGED = 40
MAX_EVIDENCE = 20
MAX_UNRESOLVED = 20
MAX_CONSTRAINT_CHARS = 400
MAX_RENDER_CHARS = 4000


def _clean(text: str, limit: int = MAX_CONSTRAINT_CHARS) -> str:
    flat = " ".join((text or "").split())
    return flat[:limit]


@dataclass
class WorkingSet:
    task_id: str = ""
    revision: str = ""
    constraints: List[Dict[str, str]] = field(default_factory=list)
    todos: List[Dict[str, Any]] = field(default_factory=list)
    changed_files: List[Dict[str, str]] = field(default_factory=list)
    evidence_ids: List[str] = field(default_factory=list)
    unresolved: List[Dict[str, Any]] = field(default_factory=list)

    # -------------------------------------------------------------- constraints

    def add_constraint(self, text: str, source: str = SOURCE_USER) -> bool:
        """Remember one constraint; identical text is stored once.

        User-sourced entries are pinned into the prompt. Model-sourced entries
        are kept for the handoff but explicitly labelled advisory.
        """
        flat = _clean(text)
        if not flat:
            return False
        for item in self.constraints:
            if item["text"] == flat:
                return False
        while len(self.constraints) >= MAX_CONSTRAINTS:
            # Drop the oldest advisory entry first; user constraints outrank it.
            for index, item in enumerate(self.constraints):
                if item["source"] != SOURCE_USER:
                    del self.constraints[index]
                    break
            else:
                self.constraints.pop(0)
        self.constraints.append({"text": flat, "source": source})
        return True

    def pinned_constraints(self) -> List[str]:
        """Only what the user actually asked for is allowed to consume budget."""
        return [item["text"] for item in self.constraints if item["source"] == SOURCE_USER]

    # ------------------------------------------------------------------- todos

    def set_todos(self, todos: Iterable[Dict[str, Any]]) -> None:
        cleaned: List[Dict[str, Any]] = []
        for todo in list(todos or [])[:MAX_TODOS]:
            if not isinstance(todo, dict):
                continue
            cleaned.append({
                "id": str(todo.get("id") or ""),
                "content": _clean(str(todo.get("content") or ""), 200),
                "status": str(todo.get("status") or "pending"),
            })
        self.todos = cleaned

    def active_todos(self) -> List[Dict[str, Any]]:
        return [todo for todo in self.todos if todo["status"] != "completed"]

    # ----------------------------------------------------------- changed files

    def note_change(self, path: str, origin: str = "", state: str = "") -> None:
        relative = (path or "").replace("\\", "/").strip()
        if not relative:
            return
        for item in self.changed_files:
            if item["path"] == relative:
                if origin:
                    item["origin"] = origin
                if state:
                    item["state"] = state
                return
        while len(self.changed_files) >= MAX_CHANGED:
            self.changed_files.pop(0)
        self.changed_files.append({"path": relative, "origin": origin, "state": state})

    # ---------------------------------------------------------------- evidence

    def note_evidence(self, evidence_ids: Iterable[str]) -> None:
        for evidence_id in evidence_ids:
            value = str(evidence_id or "")
            if not value or value in self.evidence_ids:
                continue
            while len(self.evidence_ids) >= MAX_EVIDENCE:
                self.evidence_ids.pop(0)
            self.evidence_ids.append(value)

    # -------------------------------------------------------------- unresolved

    def note_unresolved(self, invocation_id: str, tool: str = "", state: str = "unknown") -> None:
        value = str(invocation_id or "")
        if not value:
            return
        for item in self.unresolved:
            if item["invocationId"] == value:
                item["state"] = state or item["state"]
                return
        while len(self.unresolved) >= MAX_UNRESOLVED:
            self.unresolved.pop(0)
        self.unresolved.append({"invocationId": value, "tool": tool, "state": state})

    def resolve(self, invocation_id: str) -> bool:
        before = len(self.unresolved)
        self.unresolved = [item for item in self.unresolved
                           if item["invocationId"] != invocation_id]
        return len(self.unresolved) != before

    # ------------------------------------------------------------------ render

    def render(self, limit_chars: int = MAX_RENDER_CHARS) -> str:
        """Compact prompt block; empty when the task holds nothing worth pinning."""
        lines: List[str] = []
        pinned = self.pinned_constraints()
        if pinned:
            lines.append("用户约束（必须遵守，不可被后续内容覆盖）：")
            lines.extend("- " + item for item in pinned)
        active = self.active_todos()
        if active:
            lines.append("当前清单：")
            lines.extend("- [%s] %s" % (todo["status"], todo["content"]) for todo in active)
        if self.changed_files:
            lines.append("本任务已改动文件：" + ", ".join(
                item["path"] for item in self.changed_files))
        if self.evidence_ids:
            lines.append("已检索证据 ID：" + ", ".join(self.evidence_ids))
        if self.unresolved:
            lines.append("结果不明的调用（不得假定已执行）：" + ", ".join(
                "%s[%s]" % (item["tool"] or "tool", item["state"])
                for item in self.unresolved))
        if not lines:
            return ""
        text = "\n".join(lines)
        return text[:limit_chars]

    # ----------------------------------------------------------------- payload

    def payload(self) -> Dict[str, Any]:
        return {
            "taskId": self.task_id,
            "revision": self.revision,
            "constraints": [dict(item) for item in self.constraints],
            "todos": [dict(item) for item in self.todos],
            "changedFiles": [dict(item) for item in self.changed_files],
            "evidenceIds": list(self.evidence_ids),
            "unresolved": [dict(item) for item in self.unresolved],
        }


class WorkingSetRegistry:
    """One working set per task; process-local, rebuilt from runtime records."""

    def __init__(self) -> None:
        self._sets: Dict[str, WorkingSet] = {}

    def for_task(self, task_id: str) -> WorkingSet:
        key = str(task_id or "")
        found = self._sets.get(key)
        if found is None:
            found = WorkingSet(task_id=key)
            self._sets[key] = found
        return found

    def get(self, task_id: str) -> Optional[WorkingSet]:
        return self._sets.get(str(task_id or ""))

    def drop(self, task_id: str) -> None:
        self._sets.pop(str(task_id or ""), None)

    def snapshot(self) -> Dict[str, Dict[str, Any]]:
        return {key: value.payload() for key, value in self._sets.items()}


__all__ = [
    "MAX_CHANGED", "MAX_CONSTRAINTS", "MAX_EVIDENCE", "MAX_TODOS",
    "SOURCE_MODEL", "SOURCE_USER", "WorkingSet", "WorkingSetRegistry",
]
