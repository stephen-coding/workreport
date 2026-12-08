"""Terminal command policy — compatibility surface over :mod:`agent.core.policy`.

Since 3.5 the decision is no longer "does this line start with an allowlisted
prefix".  Commands are structured requests (``mode=argv`` with an executable and
argv, or the legacy ``mode=shell`` line), and authority is bound to executable
identity, validated flags, canonical cwd and an approval hash.  See
:mod:`agent_core.agent.policy` for the rules.

This module keeps the old names so callers and the migration UI still work:

* ``DEFAULT_ALLOWLIST`` — the historical list, now surfaced as *legacy
  preferences* that require reapproval;
* ``decide(command, allowlist)`` — one-line adapter returning
  ``auto`` / ``confirm`` / ``deny``.  An allowlist entry no longer grants
  automatic authority; it is only a hint shown on the confirmation card.

Python 3.9 compatible.
"""

from typing import List, Optional

from agent_core.agent import policy
from agent_core.agent.policy import (
    ARBITRARY,
    ARGV,
    AUTO,
    BUILD_TEST,
    CONFIRM,
    DENY,
    FORBIDDEN,
    INSPECT,
    SHELL,
    CommandRequest,
    Decision,
    Grant,
    GrantStore,
    PolicyEngine,
    canonical_cwd,
    config_digest,
    legacy_preferences,
)

# The historical allowlist, kept verbatim so existing preferences can be shown
# to the user (and reapproved explicitly) instead of silently losing meaning.
# 历史白名单原样保留：只用于向用户展示并显式重新授权，不再代表自动权限。
DEFAULT_ALLOWLIST: List[str] = [
    "mvn",
    "mvnw",
    "gradle",
    "gradlew",
    "npm",
    "npx",
    "pnpm",
    "yarn",
    "pytest",
    "python -m unittest",
    "python -m pytest",
    "python3 -m unittest",
    "python3 -m pytest",
    "cargo",
    "go test",
    "go build",
    "go vet",
    "dotnet test",
    "dotnet build",
    "git status",
    "git diff",
    "git log",
    "git branch",
    "git show",
    "ls",
    "dir",
    "cat",
    "type",
    "node -v",
    "node --version",
    "java -version",
]


def normalize(command: object) -> str:
    """Collapse whitespace so ``git   status`` reads as ``git status``."""
    return " ".join(str(command or "").split())


def engine(allowlist: Optional[List[str]] = None,
           project_root: Optional[str] = None,
           project_id: str = "") -> PolicyEngine:
    """Build a policy engine whose allowlist is legacy-only."""
    entries = DEFAULT_ALLOWLIST if not allowlist else list(allowlist)
    return PolicyEngine(project_root=project_root, project_id=project_id,
                        grants=GrantStore(project_id), legacy_allowlist=entries)


def decide_request(request: CommandRequest, allowlist: Optional[List[str]] = None,
                   project_root: Optional[str] = None, trusted: bool = False,
                   task_id: str = "", engine_override: Optional[PolicyEngine] = None) -> Decision:
    """Full decision for a structured request (the path the server uses)."""
    active = engine_override or engine(allowlist, project_root)
    return active.decide(request, trusted=trusted, task_id=task_id,
                         allow_auto=trusted)


def decide(command: object, allowlist: Optional[List[str]] = None) -> str:
    """One-line adapter: ``auto`` / ``confirm`` / ``deny``.

    ``auto`` is only returned for the legacy shell form when the policy itself
    says so — which, by design, it does not for an allowlist entry.  Callers that
    need automatic execution must use :func:`decide_request` with a trusted
    workspace and a structured ``argv`` request.
    """
    request = CommandRequest(mode=SHELL, command=str(command or ""))
    return decide_request(request, allowlist=allowlist, trusted=False).action


__all__ = [
    "ARBITRARY", "ARGV", "AUTO", "BUILD_TEST", "CONFIRM", "CommandRequest",
    "DENY", "DEFAULT_ALLOWLIST", "Decision", "FORBIDDEN", "Grant", "GrantStore",
    "INSPECT", "PolicyEngine", "SHELL", "canonical_cwd", "config_digest",
    "decide", "decide_request", "engine", "legacy_preferences", "policy",
    "normalize",
]
