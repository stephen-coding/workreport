"""Structured command authorization.

The old policy matched a command *line* against executable prefixes.  That made
``git status`` safe and ``git push`` deniable, but it also meant any allowlisted
prefix carried blanket authority: ``npx some-package`` and ``mvn deploy`` ran
without a prompt (verified against the 3.4 classifier).  This module replaces the
prefix rule with four facts:

* **executable identity** — the resolved program, not a prefix of a text line;
* **validated argv profile** — a known subcommand and flag set, not arbitrary args;
* **canonical cwd** — resolved and contained in the project root;
* **operation category** — inspect / build-test / arbitrary / forbidden.

Decision classes (matching the 3.5 design):

===========  ==================================================================
inspect      automatic only in a trusted workspace, host-resolved binary,
             validated flags; never on Windows ``.cmd``/``.bat`` launchers
build-test   explicit approval, or an exact active workflow grant
arbitrary    per-attempt confirmation; grants never apply
forbidden    denied outright — no prefix, grant or setting can bypass
===========  ==================================================================

An approval binds project identity, request hash, cwd, executable identity,
configuration digest, scope, expiry and use count, and lives outside the
repository.  Legacy ``command_allowlist`` values are surfaced as *legacy
preferences*: they are shown in the confirmation UI but never regain automatic
authority.

Python 3.9 compatible.
"""

import hashlib
import os
import re
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Dict, Iterable, List, Optional, Tuple

AUTO = "auto"
CONFIRM = "confirm"
DENY = "deny"

ARGV = "argv"
SHELL = "shell"

INSPECT = "inspect"
BUILD_TEST = "build_test"
ARBITRARY = "arbitrary"
FORBIDDEN = "forbidden"

# Version probes that only print a toolchain version.  Matched as an exact argv
# list so ``node --eval`` can never ride along with ``node -v``.
_VERSION_ARGV = {
    "node": [["-v"], ["--version"]],
    "npm": [["--version"], ["-v"]],
    "java": [["-version"]],
    "javac": [["-version"]],
    "python": [["--version"], ["-V"]],
    "python3": [["--version"], ["-V"]],
    "go": [["version"]],
    "cargo": [["--version"], ["-V"]],
    "rustc": [["--version"], ["-V"]],
    "dotnet": [["--version"], ["--info"]],
    "mvn": [["-v"], ["--version"]],
    "gradle": [["-v"], ["--version"]],
    "git": [["--version"]],
}

# Constrained read-only Git inspection.  Both halves of the argv are checked:
# the flags (``--output``, ``--no-index``, ``-c core.pager=...`` fall out of the
# profile) *and* the positionals, because ``git config core.sshCommand evil``
# passes a flag-only check and rewrites the repository config.  The second tuple
# element names the positional rule, resolved through ``_GIT_POSITIONAL``.
_GIT_INSPECT_SUBCOMMANDS = {
    "status": ({None, "--short", "--porcelain", "--porcelain=v1", "--branch",
                "--untracked-files=no"}, "paths"),
    "diff": ({None, "--stat", "--name-only", "--name-status", "--shortstat",
              "--cached", "--staged", "--no-color"}, "paths"),
    "log": ({None, "--oneline", "--stat", "--name-only", "--no-color", "-n",
             "--max-count", "--since", "--until", "--author", "--pretty=oneline"},
            "paths"),
    "show": ({None, "--stat", "--oneline", "--name-only", "--no-color"}, "paths"),
    "rev-parse": ({None, "--show-toplevel", "--abbrev-ref", "--short", "--verify",
                   "--is-inside-work-tree"}, "paths"),
    "describe": ({None, "--tags", "--always", "--long", "--dirty"}, "paths"),
    "ls-files": ({None, "--modified", "--others", "--exclude-standard", "--cached"},
                 "paths"),
    # Positionals of these four are the write itself, so only the bare listing
    # form or an explicit read flag may run automatically.
    "branch": ({None, "-a", "--all", "-r", "--remotes", "-v", "--verbose",
                "--show-current", "--list"}, "none"),
    "remote": ({None, "-v", "--verbose"}, "none"),
    "tag": ({None, "--list", "-l"}, "none"),
    "config": ({None, "--get", "--list", "-l", "--local", "--global"}, "max1"),
}

# How many positional arguments a read-only subcommand may carry.
# ``paths`` is unlimited (a path or revision only narrows a read), ``max1`` is
# the ``git config <key>`` read form, and ``none`` covers subcommands whose
# first positional argument is already the write (``git tag v1``).
_GIT_POSITIONAL = {"paths": -1, "max1": 1, "none": 0}

# Git settings that execute code or a pager.  Forced off for automatic profiles
# so a repository's own configuration cannot turn ``git diff`` into a shell.
GIT_SAFE_CONFIG = (
    ("core.pager", "cat"),
    ("core.fsmonitor", "false"),
    ("diff.external", ""),
    ("core.hooksPath", os.devnull),
    ("protocol.ext.allow", "never"),
)

# Build/test executables: arbitrary project code runs, so these are never
# automatic without an exact grant, and the confirmation UI must say so.
_BUILD_TEST_EXECUTABLES = frozenset((
    "mvn", "mvnw", "gradle", "gradlew", "npm", "pnpm", "yarn", "npx",
    "pytest", "tox", "nox", "cargo", "go", "dotnet", "msbuild", "make",
    "cmake", "ninja", "bazel", "python", "python3", "py", "node", "java",
    "javac", "kotlinc", "rspec", "phpunit", "composer", "bundle", "rake",
    "ant", "sbt", "flutter", "swift", "zig", "deno", "bun",
))

# Denied in these releases.  Publishing, pushing and history rewriting are the
# user's own operations; no grant, setting or prefix may authorise them.
_FORBIDDEN_ARGV = (
    ("git", ("push",)),
    ("git", ("reset", "--hard")),
    ("git", ("clean", "-")),
    ("git", ("filter-branch",)),
    ("git", ("reflog", "delete")),
    ("git", ("branch", "-D")),
    ("git", ("branch", "-d")),
    ("git", ("tag", "-d")),
    ("git", ("checkout", "--")),
    ("npm", ("publish",)),
    ("pnpm", ("publish",)),
    ("yarn", ("publish",)),
    ("mvn", ("deploy",)),
    ("mvn", ("release:prepare",)),
    ("mvn", ("release:perform",)),
    ("gradle", ("publish",)),
    ("gradlew", ("publish",)),
    ("dotnet", ("nuget", "push")),
    ("cargo", ("publish",)),
    ("twine", ("upload",)),
    ("pip", ("upload",)),
)

# Matched as case-insensitive substrings of the whole command line, for the
# legacy shell form (where ``ls && rm -rf .`` must still be caught).
_FORBIDDEN_PATTERNS = (
    "rm -rf", "rm -fr", "rm -r /", "rm --recursive",
    "del /f", "del /s", "del /q", "rd /s", "rmdir /s",
    "format ", "mkfs", "diskpart", "shutdown", "reboot",
    ":(){", "git reset --hard", "git push", "git clean -",
    "git filter-branch", "git branch -d", "git branch -D",
    "curl | sh", "curl|sh", "wget | sh", "wget|sh",
    "invoke-expression", "iex(",
)

_PIPE_INTERPRETER = re.compile(r"^(sh|bash|zsh|powershell|pwsh|iex)(\s|$)")

# Shell metacharacters that turn an argv request back into an interpreted line.
_SHELL_META = re.compile(r"[|&;<>`$\n]")

_WRAPPER_SUFFIXES = (".cmd", ".bat", ".ps1", ".sh")

# Files whose change invalidates outstanding grants: editing a build script or
# bumping a lockfile must not inherit yesterday's approval.
CONFIG_PATHS = (
    "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
    "settings.gradle.kts", "gradle.properties", "gradle-wrapper.properties",
    "package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock",
    "pyproject.toml", "requirements.txt", "setup.cfg", "tox.ini",
    "Cargo.toml", "Cargo.lock", "go.mod", "go.sum", "Makefile",
    "CMakeLists.txt", "build.sbt", ".mvn/wrapper/maven-wrapper.properties",
    "global.json", "Directory.Build.props", ".editorconfig",
)

DEFAULT_GRANT_TTL_SEC = 900.0
DEFAULT_GRANT_USES = 1
MAX_GRANTS_PER_TASK = 10


# ---------------------------------------------------------------------------
# Requests
# ---------------------------------------------------------------------------

@dataclass
class CommandRequest:
    """One ``run_command`` payload normalised into a comparable identity."""

    mode: str = SHELL
    executable: str = ""
    args: List[str] = field(default_factory=list)
    command: str = ""
    cwd: str = "."
    timeout_sec: float = 120.0

    @classmethod
    def parse(cls, arguments: Optional[Dict[str, Any]]) -> "CommandRequest":
        data = arguments or {}
        mode = str(data.get("mode") or "").strip().lower()
        executable = str(data.get("executable") or "").strip()
        raw_args = data.get("args")
        args: List[str] = []
        if isinstance(raw_args, list):
            args = [str(item) for item in raw_args if isinstance(item, str)]
        command = str(data.get("command") or "")
        if not mode:
            mode = ARGV if (executable or args) and not command.strip() else SHELL
        try:
            timeout = float(data.get("timeout_sec") or 120)
        except (TypeError, ValueError):
            timeout = 120.0
        return cls(mode=mode, executable=executable, args=args, command=command,
                   cwd=str(data.get("cwd") or "."), timeout_sec=timeout)

    def text(self) -> str:
        if self.mode == ARGV:
            return " ".join([self.executable] + self.args).strip()
        return " ".join(self.command.split())

    def canonical(self) -> str:
        """Stable identity: mode, executable, argv, canonical cwd."""
        return "|".join((
            self.mode,
            self.executable.strip().lower(),
            "\x1f".join(self.args),
            self.cwd or ".",
        ))

    def request_hash(self, length: int = 16) -> str:
        return hashlib.sha256(self.canonical().encode("utf-8", "ignore")).hexdigest()[:length]

    def display_label(self, limit: int = 120) -> str:
        """What the confirmation card shows; secrets are the redactor's job."""
        label = self.text()
        return label if len(label) <= limit else label[:limit] + "..."

    def base_executable(self) -> str:
        name = self.executable.replace("\\", "/").rsplit("/", 1)[-1]
        return name.strip().lower()


# ---------------------------------------------------------------------------
# Grants
# ---------------------------------------------------------------------------

@dataclass
class Grant:
    grant_id: str
    project_id: str
    request_hash: str
    cwd: str
    executable: str
    config_digest: str
    task_id: str
    scope: str
    expires_at: float
    uses_left: int = DEFAULT_GRANT_USES
    created_at: float = field(default_factory=time.time)

    def active(self, now: Optional[float] = None) -> bool:
        moment = time.time() if now is None else now
        return self.uses_left > 0 and self.expires_at > moment

    def payload(self) -> Dict[str, Any]:
        return {
            "grantId": self.grant_id,
            "requestHash": self.request_hash,
            "cwd": self.cwd,
            "executable": self.executable,
            "taskId": self.task_id,
            "scope": self.scope,
            "expiresAt": int(self.expires_at),
            "usesLeft": self.uses_left,
        }


class GrantStore:
    """Approval bindings for one Core process; persistence is the caller's job."""

    def __init__(self, project_id: str = "", max_per_task: int = MAX_GRANTS_PER_TASK) -> None:
        self.project_id = project_id
        self.max_per_task = max_per_task
        self._grants: Dict[str, Grant] = {}

    def issue(self, request: CommandRequest, config_digest: str, task_id: str,
              scope: str = "task", ttl: float = DEFAULT_GRANT_TTL_SEC,
              uses: int = DEFAULT_GRANT_USES) -> Grant:
        mine = [grant for grant in self._grants.values() if grant.task_id == task_id]
        if len(mine) >= self.max_per_task:
            # Oldest first: the newest approval is the one the user just gave.
            mine.sort(key=lambda grant: grant.created_at)
            self._grants.pop(mine[0].grant_id, None)
        grant = Grant(grant_id=uuid.uuid4().hex[:12], project_id=self.project_id,
                      request_hash=request.request_hash(), cwd=request.cwd or ".",
                      executable=request.base_executable(), config_digest=config_digest,
                      task_id=task_id, scope=scope, expires_at=time.time() + ttl,
                      uses_left=max(1, int(uses)))
        self._grants[grant.grant_id] = grant
        return grant

    def consume(self, request: CommandRequest, config_digest: str,
                task_id: str) -> Optional[Grant]:
        """Return a matching live grant and burn one use; None means "ask"."""
        digest = request.request_hash()
        for grant in list(self._grants.values()):
            if not grant.active():
                self._grants.pop(grant.grant_id, None)
                continue
            if (grant.request_hash == digest and grant.executable == request.base_executable()
                    and grant.cwd == (request.cwd or ".")
                    and grant.config_digest == config_digest
                    and (not grant.task_id or grant.task_id == task_id)):
                grant.uses_left -= 1
                if grant.uses_left <= 0:
                    self._grants.pop(grant.grant_id, None)
                return grant
        return None

    def revoke_on_config_change(self, config_digest: str) -> int:
        stale = [gid for gid, grant in self._grants.items()
                 if grant.config_digest != config_digest]
        for gid in stale:
            self._grants.pop(gid, None)
        return len(stale)

    def revoke_task(self, task_id: str) -> int:
        stale = [gid for gid, grant in self._grants.items() if grant.task_id == task_id]
        for gid in stale:
            self._grants.pop(gid, None)
        return len(stale)

    def revoke_all(self) -> None:
        self._grants.clear()

    def snapshot(self) -> List[Dict[str, Any]]:
        return [grant.payload() for grant in self._grants.values() if grant.active()]


# ---------------------------------------------------------------------------
# Policy decisions
# ---------------------------------------------------------------------------

@dataclass
class Decision:
    action: str = CONFIRM
    category: str = ARBITRARY
    reason: str = ""
    request_hash: str = ""
    executable: str = ""
    cwd: str = ""
    grant_id: str = ""
    env: Dict[str, str] = field(default_factory=dict)
    normalized_argv: List[str] = field(default_factory=list)
    legacy: bool = False

    @property
    def allowed_without_prompt(self) -> bool:
        return self.action == AUTO

    def payload(self) -> Dict[str, Any]:
        return {
            "action": self.action,
            "category": self.category,
            "reason": self.reason,
            "requestHash": self.request_hash,
            "executable": self.executable,
            "cwd": self.cwd,
            "grantId": self.grant_id or None,
            "env": dict(self.env) or None,
            "argv": list(self.normalized_argv) or None,
            "legacy": self.legacy or None,
        }


def canonical_cwd(project_root: Optional[str], cwd: str) -> Tuple[Optional[str], str]:
    """Resolve ``cwd`` and keep it inside the project.

    Returns ``(resolved, "")`` on success and ``(None, reason)`` when the path
    escapes the root — a shell started in ``C:\\Windows`` is not this project's
    business even if every argv token looked harmless.
    """
    raw = (cwd or ".").strip() or "."
    if not project_root:
        return raw.replace("\\", "/"), ""
    root = os.path.realpath(project_root)
    candidate = raw if os.path.isabs(raw) else os.path.join(root, raw)
    resolved = os.path.realpath(candidate)
    try:
        common = os.path.commonpath([root, resolved])
    except ValueError:  # different drives on Windows
        return None, "cwd 不在项目目录内"
    if os.path.normcase(common) != os.path.normcase(root):
        return None, "cwd 不在项目目录内"
    return resolved, ""


def config_digest(project_root: Optional[str], extra_files: Iterable[str] = ()) -> str:
    """Digest of build scripts/lockfiles; grants die when these change."""
    if not project_root or not os.path.isdir(project_root):
        return ""
    digest = hashlib.sha256()
    names = list(CONFIG_PATHS) + [name for name in extra_files if name]
    for name in names:
        path = os.path.join(project_root, name.replace("/", os.sep))
        try:
            with open(path, "rb") as handle:
                data = handle.read(256 * 1024)
        except OSError:
            continue
        digest.update(name.encode("utf-8", "ignore"))
        digest.update(b"\0")
        digest.update(data)
    return digest.hexdigest()[:16]


def _argv_forbidden(executable: str, args: List[str]) -> Optional[str]:
    joined = [str(item) for item in args]
    for name, prefix in _FORBIDDEN_ARGV:
        if executable != name:
            continue
        if len(joined) >= len(prefix) and tuple(joined[:len(prefix)]) == prefix:
            return "%s %s" % (name, " ".join(prefix))
    return None


def _git_inspect(args: List[str]) -> Optional[List[str]]:
    """Return a safe argv (with pager/fsmonitor overrides) or None."""
    if not args:
        return None
    sub = args[0]
    profile = _GIT_INSPECT_SUBCOMMANDS.get(sub)
    if profile is None:
        return None
    allowed, positional_rule = profile
    limit = _GIT_POSITIONAL[positional_rule]
    positional = 0
    after_separator = False
    for token in args[1:]:
        if not after_separator and token == "--":
            after_separator = True
            continue
        if not after_separator and token.startswith("-"):
            if token in allowed:
                continue
            # ``-n5`` / ``--max-count=5`` style numeric forms stay inside the profile.
            head = token.split("=", 1)[0]
            if head in allowed and token != head:
                continue
            if sub == "log" and re.fullmatch(r"-n\d{1,4}", token):
                continue
            return None
        positional += 1
    if limit >= 0 and positional > limit:
        # The positional form is the write itself (``git config k v``, ``git tag v1``,
        # ``git remote add origin ...``): leave it to a per-attempt confirmation.
        # 位置参数就是写操作本身：退回逐次确认，不能自动执行。
        return None
    return list(args)


class PolicyEngine:
    """Decides ``auto`` / ``confirm`` / ``deny`` for one command request."""

    def __init__(self, project_root: Optional[str] = None, project_id: str = "",
                 grants: Optional[GrantStore] = None,
                 legacy_allowlist: Optional[List[str]] = None) -> None:
        self.project_root = project_root
        self.project_id = project_id
        self.grants = grants if grants is not None else GrantStore(project_id)
        self.legacy_allowlist = [entry.strip() for entry in (legacy_allowlist or [])
                                 if entry and entry.strip()]

    # -- helpers ---------------------------------------------------------

    def _legacy_match(self, text: str) -> Optional[str]:
        lowered = text.lower()
        for entry in self.legacy_allowlist:
            prefix = entry.lower()
            if lowered == prefix or lowered.startswith(prefix + " "):
                return entry
        return None

    def _shell_forbidden(self, text: str) -> Optional[str]:
        lowered = text.lower()
        for pattern in _FORBIDDEN_PATTERNS:
            if pattern in lowered:
                return pattern
        for piped in lowered.split("|")[1:]:
            if _PIPE_INTERPRETER.match(piped.strip()):
                return "pipe-to-interpreter"
        return None

    # -- main ------------------------------------------------------------

    def decide(self, request: CommandRequest, trusted: bool = False,
               task_id: str = "", allow_auto: bool = True) -> Decision:
        base = Decision(request_hash=request.request_hash(),
                        executable=request.base_executable(), cwd=request.cwd or ".")
        resolved, cwd_error = canonical_cwd(self.project_root, request.cwd)
        if cwd_error:
            base.action = DENY
            base.category = FORBIDDEN
            base.reason = cwd_error
            return base
        base.cwd = resolved or request.cwd or "."

        text = request.text()
        if not text.strip():
            base.action = DENY
            base.category = FORBIDDEN
            base.reason = "空命令"
            return base

        if request.mode == SHELL:
            hit = self._shell_forbidden(text)
            if hit:
                base.action = DENY
                base.category = FORBIDDEN
                base.reason = "命令包含被禁止的操作（%s）" % hit
                return base
            # A shell line can never be an inspect profile: its payload is not
            # visible to an allowlist.
            if _SHELL_META.search(text):
                base.category = ARBITRARY
                base.reason = "shell 命令包含重定向/管道/展开，需逐次确认"
            else:
                base.category = ARBITRARY
                base.reason = "任意 shell 命令需逐次确认"
            base.action = CONFIRM
            legacy = self._legacy_match(text)
            if legacy:
                base.legacy = True
                base.reason += "（旧白名单项 %r 只作提示，不再自动放行）" % legacy
            return base

        executable = request.base_executable()
        if not executable:
            base.action = DENY
            base.category = FORBIDDEN
            base.reason = "缺少可执行程序"
            return base
        if executable.endswith(_WRAPPER_SUFFIXES):
            # Windows ``.cmd``/``.bat`` launch a shell: never a safe direct-argv probe.
            base.category = ARBITRARY
            base.reason = "批处理/脚本包装器按任意命令处理，需逐次确认"
            base.action = CONFIRM
            return base
        for token in [executable] + list(request.args):
            if _SHELL_META.search(str(token)):
                base.category = ARBITRARY
                base.reason = "argv 中包含 shell 元字符，需逐次确认"
                base.action = CONFIRM
                return base

        forbidden = _argv_forbidden(executable, request.args)
        if forbidden:
            base.action = DENY
            base.category = FORBIDDEN
            base.reason = "发布、推送与历史重写在当前版本一律拒绝（%s）" % forbidden
            return base

        version_ok = any(request.args == shape for shape in _VERSION_ARGV.get(executable, []))
        git_argv = _git_inspect(request.args) if executable == "git" else None
        if version_ok or git_argv is not None:
            base.category = INSPECT
            if git_argv is not None:
                # Force the dangerous Git execution hooks off for the automatic profile.
                base.normalized_argv = []
                for key, value in GIT_SAFE_CONFIG:
                    base.normalized_argv.extend(["-c", "%s=%s" % (key, value)])
                base.normalized_argv.extend(git_argv)
                base.env.update({"GIT_PAGER": "cat", "PAGER": "cat",
                                 "GIT_EXTERNAL_DIFF": "", "GIT_TERMINAL_PROMPT": "0"})
            if not trusted:
                base.action = CONFIRM
                base.reason = "只读探查需要在受信任的工作区中自动执行"
            elif not allow_auto:
                base.action = CONFIRM
                base.reason = "当前会话不允许自动执行命令"
            else:
                base.action = AUTO
                base.reason = "受信任工作区内的只读探查"
            return base

        if executable in _BUILD_TEST_EXECUTABLES or executable.startswith("python"):
            base.category = BUILD_TEST
            digest = config_digest(self.project_root)
            grant = self.grants.consume(request, digest, task_id) if trusted else None
            if grant is not None:
                base.action = AUTO
                base.grant_id = grant.grant_id
                base.reason = "命中已授权的验证流程（构建/测试会执行项目代码）"
            else:
                base.action = CONFIRM
                base.reason = "构建/测试会执行项目代码，需明确授权"
            return base

        base.category = ARBITRARY
        base.action = CONFIRM
        base.reason = "未识别的可执行程序，需逐次确认"
        legacy = self._legacy_match(text)
        if legacy:
            base.legacy = True
            base.reason += "（旧白名单项 %r 只作提示，不再自动放行）" % legacy
        return base

    def approve(self, request: CommandRequest, task_id: str,
                scope: str = "task", ttl: float = DEFAULT_GRANT_TTL_SEC,
                uses: int = DEFAULT_GRANT_USES) -> Grant:
        return self.grants.issue(request, config_digest(self.project_root),
                                 task_id, scope=scope, ttl=ttl, uses=uses)


def legacy_preferences(allowlist: Optional[List[str]]) -> List[Dict[str, Any]]:
    """Legacy allowlist entries, explicitly marked as needing reapproval."""
    return [{"entry": entry, "legacy": True, "automatic": False}
            for entry in (allowlist or []) if entry and entry.strip()]


__all__ = [
    "AUTO", "CONFIRM", "DENY", "ARGV", "SHELL",
    "INSPECT", "BUILD_TEST", "ARBITRARY", "FORBIDDEN",
    "CommandRequest", "Decision", "Grant", "GrantStore", "PolicyEngine",
    "canonical_cwd", "config_digest", "legacy_preferences", "GIT_SAFE_CONFIG",
]
