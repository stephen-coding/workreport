"""Discovery policy: which files may enter the index at all.

Privacy comes before ranking.  A file that is excluded must never reach an
embedding request, so exclusions are applied while *scanning*, not after vector
scoring (the 3.4 implementation filtered paths after ranking, which could send
excluded source to the embedding provider).

Rule sources, in application order:

1. **Mandatory exclusions** — VCS internals, dependency/generated directories,
   agent state, and credential files.  User rules can narrow access but cannot
   override these.
2. **``.agentignore``** — project-level explicit exclusions, same syntax as
   ``.gitignore`` (nested files supported).
3. **``.gitignore``** — nested, deeper rules override shallower ones, later rules
   override earlier ones.

Containment is checked before any read: a path that resolves (through symlinks or
junctions) outside the project root is never eligible.

Python 3.9 compatible.
"""

import logging
import os
import re
from dataclasses import dataclass
from functools import lru_cache
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

LOGGER = logging.getLogger(__name__)

# Never indexed, never negatable: credentials and agent state must not leak into
# prompts even if a repository asks for them.
MANDATORY_DIR_PARTS = frozenset((
    ".git", ".hg", ".svn", ".idea", ".gradle", ".mvn/wrapper-state",
    ".agent", ".agent-state", "changes-v1", "executions-v1",
    "node_modules", "bower_components", "vendor", "third_party",
    "__pycache__", ".mypy_cache", ".pytest_cache", ".ruff_cache", ".tox",
    "target", "build", "dist", "out", "bin", "obj", ".next", ".nuxt",
    "coverage", ".coverage", ".venv", "venv", "env", "site-packages",
))

MANDATORY_FILE_PATTERNS = (
    ".env", ".env.*", "*.pem", "*.key", "*.pfx", "*.p12", "*.jks", "*.keystore",
    "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "*.ppk",
    ".npmrc", ".pypirc", ".netrc", ".git-credentials", "credentials",
    "credentials.json", "secrets.json", "secrets.yml", "secrets.yaml",
    "*.sqlite", "*.sqlite3", "*.db", "*.pdb",
)

IGNORE_FILES = (".agentignore", ".gitignore")


@dataclass
class Rule:
    pattern: str          # normalised glob, relative to ``base``
    negated: bool
    dir_only: bool
    base: str             # project-relative directory of the rule file ("" = root)
    source: str           # ".agentignore" / ".gitignore" / "<mandatory>"


def _to_regex(pattern: str) -> "re.Pattern":
    """Translate a gitignore-style glob to a regex over project-relative paths.

    Cached: eligibility runs once per file per reconciliation, and recompiling
    every rule for every file made a 10k-file scan quadratic.
    """
    return _compile_glob(pattern)


@lru_cache(maxsize=4096)
def _compile_glob(pattern: str) -> "re.Pattern":
    text = pattern.replace("\\", "/").lstrip("/")
    out = ["^"]
    index = 0
    length = len(text)
    while index < length:
        char = text[index]
        if char == "*":
            if text[index:index + 3] == "**/":
                out.append("(?:.*/)?")
                index += 3
                continue
            if text[index:index + 2] == "**":
                out.append(".*")
                index += 2
                continue
            out.append("[^/]*")
            index += 1
            continue
        if char == "?":
            out.append("[^/]")
            index += 1
            continue
        if char == "[":
            end = text.find("]", index + 1)
            if end == -1:
                out.append(re.escape(char))
                index += 1
                continue
            out.append(text[index:end + 1])
            index = end + 1
            continue
        out.append(re.escape(char))
        index += 1
    out.append("(?:/.*)?$" if text.endswith("/") else "$")
    try:
        return re.compile("".join(out))
    except re.error:  # pragma: no cover - defensive
        return re.compile(r"^$")


class IgnorePolicy:
    """Decides eligibility for one project root."""

    def __init__(self, project_root: Optional[str], extra_rules: Sequence[str] = (),
                 max_ignore_bytes: int = 256 * 1024) -> None:
        self.project_root = project_root
        self.max_ignore_bytes = max_ignore_bytes
        self.mandatory_regex = [_to_regex(pattern) for pattern in MANDATORY_FILE_PATTERNS]
        self.rules: List[Rule] = []
        self._load_errors: List[str] = []
        if extra_rules:
            for line in extra_rules:
                rule = self._parse_line(line, "", "<user>")
                if rule is not None:
                    self.rules.append(rule)
        if project_root and os.path.isdir(project_root):
            self._load_rules()

    # ------------------------------------------------------------------ loading

    def _load_rules(self) -> None:
        root = self.project_root or ""
        for current, dirs, files in os.walk(root):
            dirs[:] = [name for name in dirs if name not in MANDATORY_DIR_PARTS]
            relative_dir = os.path.relpath(current, root).replace("\\", "/")
            base = "" if relative_dir == "." else relative_dir
            for name in IGNORE_FILES:
                if name not in files:
                    continue
                path = os.path.join(current, name)
                try:
                    if os.path.getsize(path) > self.max_ignore_bytes:
                        self._load_errors.append("%s: 规则文件过大，已忽略" % path)
                        continue
                    with open(path, "r", encoding="utf-8", errors="replace") as handle:
                        for line in handle:
                            rule = self._parse_line(line, base, name)
                            if rule is not None:
                                self.rules.append(rule)
                except OSError:
                    self._load_errors.append("%s: 无法读取" % path)

    @staticmethod
    def _parse_line(line: str, base: str, source: str) -> Optional[Rule]:
        text = (line or "").strip()
        if not text or text.startswith("#"):
            return None
        negated = text.startswith("!")
        if negated:
            text = text[1:].strip()
        dir_only = text.endswith("/")
        if not text:
            return None
        anchored = text.startswith("/")
        if anchored:
            text = text.lstrip("/")
        if base:
            # A rule inside a nested ignore file is relative to that directory, and a
            # bare name there matches at any depth below it.
            if not anchored and "/" not in text.rstrip("/"):
                text = base + "/**/" + text
            else:
                text = base + "/" + text
        elif not anchored and "/" not in text.rstrip("/"):
            # Git semantics: a pattern without a slash matches at any depth. Treating
            # it as root-anchored indexed files the project had already excluded.
            # gitignore 里不带斜杠的裸模式本应匹配任意层级，只按根目录锚定会漏排除嵌套文件。
            text = "**/" + text
        if dir_only:
            # "build/" excludes everything below it, wherever the rule sits.
            text = text.rstrip("/") + "/**"
        return Rule(pattern=text, negated=negated, dir_only=dir_only,
                    base="", source=source)

    @property
    def errors(self) -> List[str]:
        return list(self._load_errors)

    # ---------------------------------------------------------------- decisions

    def mandatory_reason(self, relative: str) -> Optional[str]:
        path = relative.replace("\\", "/").lstrip("/")
        parts = path.split("/")
        for part in parts[:-1]:
            if part in MANDATORY_DIR_PARTS:
                return "vcs-or-generated:%s" % part
        name = parts[-1]
        if name in MANDATORY_DIR_PARTS:
            return "vcs-or-generated:%s" % name
        for regex in self.mandatory_regex:
            if regex.match(name):
                return "credential-or-database"
        return None

    def rule_verdict(self, relative: str) -> Optional[Rule]:
        """Last matching rule wins; mandates are checked separately."""
        path = relative.replace("\\", "/").lstrip("/")
        verdict: Optional[Rule] = None
        for rule in self.rules:
            if _to_regex(rule.pattern).match(path):
                verdict = rule
        return verdict

    def exclusion_reason(self, relative: str) -> Optional[str]:
        """None means eligible; otherwise the reason it must not be indexed."""
        if not relative or relative.startswith("../") or os.path.isabs(relative):
            return "outside-project"
        mandate = self.mandatory_reason(relative)
        if mandate:
            return mandate
        rule = self.rule_verdict(relative)
        if rule is not None and not rule.negated:
            return "%s:%s" % (rule.source, rule.pattern)
        return None

    def is_eligible(self, relative: str) -> bool:
        return self.exclusion_reason(relative) is None

    def contained(self, absolute: str) -> bool:
        """Realpath containment: a symlink cannot smuggle outside the project."""
        root = self.project_root
        if not root:
            return True
        try:
            real_root = os.path.realpath(root)
            real_path = os.path.realpath(absolute)
            return os.path.commonpath([real_root, real_path]) == real_root
        except (ValueError, OSError):
            return False

    def summary(self) -> Dict[str, object]:
        by_source: Dict[str, int] = {}
        for rule in self.rules:
            by_source[rule.source] = by_source.get(rule.source, 0) + 1
        return {
            "rules": len(self.rules),
            "bySource": by_source,
            "mandatoryPatterns": len(MANDATORY_FILE_PATTERNS),
            "errors": list(self._load_errors),
        }


def iter_eligible(project_root: Optional[str], is_indexable,
                  policy: Optional[IgnorePolicy] = None,
                  max_files: int = 50000,
                  max_bytes: int = 400 * 1024) -> Tuple[List[str], Dict[str, object]]:
    """Yield eligible project-relative paths plus a coverage report.

    Coverage is explicit: when the file ceiling is hit the caller must report
    partial coverage instead of silently indexing a subset.
    """
    if not project_root or not os.path.isdir(project_root):
        return [], {"truncated": False, "skipped": 0, "reasons": {}}
    active = policy or IgnorePolicy(project_root)
    files: List[str] = []
    reasons: Dict[str, int] = {}
    truncated = False
    for current, dirs, names in os.walk(project_root):
        dirs[:] = [name for name in dirs if name not in MANDATORY_DIR_PARTS]
        relative_dir = os.path.relpath(current, project_root).replace("\\", "/")
        for name in names:
            relative = name if relative_dir == "." else relative_dir + "/" + name
            if not is_indexable(name):
                continue
            reason = active.exclusion_reason(relative)
            if reason:
                reasons[reason] = reasons.get(reason, 0) + 1
                continue
            absolute = os.path.join(current, name)
            if not active.contained(absolute):
                reasons["outside-project"] = reasons.get("outside-project", 0) + 1
                continue
            try:
                if os.path.getsize(absolute) > max_bytes:
                    reasons["too-large"] = reasons.get("too-large", 0) + 1
                    continue
            except OSError:
                reasons["unreadable"] = reasons.get("unreadable", 0) + 1
                continue
            files.append(relative)
            if len(files) >= max_files:
                truncated = True
                break
        if truncated:
            break
    return files, {"truncated": truncated, "skipped": sum(reasons.values()),
                   "reasons": reasons}


__all__ = [
    "IGNORE_FILES", "IgnorePolicy", "MANDATORY_DIR_PARTS", "MANDATORY_FILE_PATTERNS",
    "Rule", "iter_eligible",
]
