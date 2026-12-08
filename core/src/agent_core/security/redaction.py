"""Secret-safe diagnostics helpers.

Diagnostics exist to explain *what* happened, not to archive the user's source.
Every event therefore passes through a whitelist of metadata fields; anything
else is reduced to a category, count, hash or state.  Exception text is the one
unavoidable free-text channel, so it is recursively scrubbed against registered
secrets and a set of high-signal token shapes before it is written.

Python 3.9 compatible.
"""

import hashlib
import re
from typing import Any, Dict, Iterable, List, Optional

# Fields that may carry a literal value into a trace.  Everything else is
# metadata: dropping unknown keys is what keeps prompt excerpts, source
# snippets, raw command lines and merged settings out of the log by construction.
METADATA_FIELDS = frozenset((
    "ts", "kind", "session", "task", "taskId", "sessionId", "round", "maxRounds",
    "history", "tools", "toolCalls", "tool", "call", "invocation", "invocationId",
    "permission", "member", "model", "provider", "team", "skill", "elapsedMs",
    "ms", "durationMs", "error", "errorCode", "code", "state", "stage", "ok",
    "eventKind", "id", "role", "capability", "summary", "reason", "rounds",
    "llmCalls", "toolFails", "subagents", "dispatchErrors", "failedTools",
    "truncated", "tokens", "pending", "count", "limit", "trustEpoch", "trust",
    "outcome", "stopReason", "verification", "review", "generation", "files",
    "chunks", "dim", "bytes", "hash", "digest", "exitCode", "category", "scope",
    "server", "confirmKind", "timeoutSec", "attempts", "questions", "path",
    "evidenceId", "freshness", "status", "profileId", "verificationId",
    "requestId", "reserved", "settled", "estimated", "rootBudget", "source",
    "note", "snapshot", "page", "ready", "barrier", "reconciled", "unknown",
    "message", "name", "index", "total", "done", "changed",
))

# Keys whose *name* is enough to prove the value must never be logged.
_SECRET_NAME = re.compile(
    r"(api[_-]?key|secret|token|password|passwd|credential|authorization|bearer)",
    re.IGNORECASE)

# Token shapes worth scrubbing even when they were never registered: provider
# keys, HTTP auth headers and the value part of ``KEY=secret`` pairs.
_TOKEN_SHAPES = (
    re.compile(r"\b(sk|pk|rk)-[A-Za-z0-9_\-]{12,}\b"),
    re.compile(r"(?i)\bbearer\s+[A-Za-z0-9._\-]{8,}"),
    re.compile(r"(?i)\b(x-api-key|api[_-]?key|authorization)\b\s*[:=]\s*\S+"),
)

_REDACTED = "[redacted]"


class Redactor:
    """Collects known secrets and scrubs free text before it reaches a trace."""

    def __init__(self, secrets: Optional[Iterable[str]] = None) -> None:
        self._secrets: List[str] = []
        for value in secrets or ():
            self.register(value)

    def register(self, value: Any) -> None:
        text = str(value or "")
        # One-character values would shred every message; 6 is the shortest key
        # this project realistically accepts.
        if len(text) >= 6 and text not in self._secrets:
            self._secrets.append(text)
        # Longest first so a key that contains another key is replaced whole.
        self._secrets.sort(key=len, reverse=True)

    def clear(self) -> None:
        self._secrets = []

    def text(self, value: Any, limit: int = 240) -> str:
        rendered = "" if value is None else str(value)
        for secret in self._secrets:
            rendered = rendered.replace(secret, _REDACTED)
        for pattern in _TOKEN_SHAPES:
            rendered = pattern.sub(_REDACTED, rendered)
        rendered = " ".join(rendered.split())
        return rendered if len(rendered) <= limit else rendered[:limit] + "..."

    def value(self, value: Any, key: str = "", depth: int = 0) -> Any:
        """Recursively drop secret-bearing fields and scrub the rest."""
        if depth > 4:
            return "[depth]"
        if key and _SECRET_NAME.search(key):
            return _REDACTED
        if isinstance(value, dict):
            return {str(k): self.value(v, str(k), depth + 1)
                    for k, v in list(value.items())[:40]}
        if isinstance(value, (list, tuple)):
            items = [self.value(v, "", depth + 1) for v in list(value)[:40]]
            if len(value) > 40:
                items.append("+%d" % (len(value) - 40))
            return items
        if isinstance(value, str):
            return self.text(value)
        return value

    def scrub_event(self, kind: str, fields: Dict[str, Any]) -> Dict[str, Any]:
        """Return only whitelisted metadata, with free text scrubbed.

        A whitelisted key still loses its value when the key name looks secret,
        and ``error``/``message``/``summary`` are scrubbed because they can echo
        provider output that contains a key.
        """
        clean: Dict[str, Any] = {}
        for key, value in fields.items():
            if value is None:
                continue
            if key not in METADATA_FIELDS:
                clean["dropped"] = (clean.get("dropped") or 0) + 1
                continue
            if _SECRET_NAME.search(str(key)):
                clean[key] = _REDACTED
                continue
            if key in ("error", "message", "summary", "detail", "path", "reason"):
                clean[key] = self.text(value, 200 if key != "path" else 240)
                continue
            if isinstance(value, (str, int, float, bool)):
                clean[key] = value
            else:
                clean[key] = self.value(value, str(key))
        return clean


# Process-wide redactor: settings/update registers the live API keys here so
# later exception text can never echo them back.
_global = Redactor()


def global_redactor() -> Redactor:
    return _global


def register_secret(value: Any) -> None:
    _global.register(value)


def redact_text(value: Any, limit: int = 240) -> str:
    return _global.text(value, limit)


def redact_value(value: Any) -> Any:
    return _global.value(value)


def field_paths(errors: Iterable[Dict[str, Any]]) -> List[str]:
    """Validation errors reduced to dotted field paths (never the values)."""
    paths = []
    for item in errors or ():
        path = str(item.get("path") or item.get("field") or "")
        if path:
            paths.append(path)
    return paths


def digest(value: Any, length: int = 16) -> str:
    """Stable short hash for request/command/configuration identities."""
    text = value if isinstance(value, str) else repr(value)
    return hashlib.sha256(text.encode("utf-8", "ignore")).hexdigest()[:length]
