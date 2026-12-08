"""Workspace trust: the host's answer to "may this project run code?".

States are ``restricted``, ``trusted`` and ``revoked``, each paired with a
monotonically increasing ``trustEpoch``.  Trust is *host* state: it is not a
project-editable setting, and a repository file can never grant it.

In restricted mode the Core refuses to:

* probe or execute workspace-derived interpreters, Core sources or executables;
* load project skills, teams, memory instructions or MCP configuration;
* read project code into prompts, index source, or request inline completion;
* start project commands.

Shell-local history/review inspection and metadata-only diagnostics stay
available, because reading a ledger the user already owns is not project code
execution.

Trusting a project does **not** trust every MCP server or every command:
endpoints, credentials, interpreter selection and permission grants remain
separate host authority.

Python 3.9 compatible.
"""

import logging
import time
from dataclasses import dataclass, field
from typing import Any, Dict, Optional

from agent_core.protocol import ErrorCode, RpcError

LOGGER = logging.getLogger(__name__)

TRUST_CAPABILITY = "workspace-trust-v1"

RESTRICTED = "restricted"
TRUSTED = "trusted"
REVOKED = "revoked"


class TrustRequired(RpcError):
    def __init__(self, message: str) -> None:
        super().__init__(ErrorCode.TRUST_REQUIRED, message)


@dataclass
class TrustState:
    state: str = RESTRICTED
    epoch: int = 0
    root: str = ""
    # True when the shell never advertised the trust contract.  Legacy shells
    # keep chatting, but a command never becomes automatic without trust.
    unmanaged: bool = False
    updated_at: float = field(default_factory=time.time)

    def payload(self) -> Dict[str, Any]:
        return {
            "state": self.state,
            "epoch": self.epoch,
            "root": self.root,
            "unmanaged": self.unmanaged,
            "updatedAt": int(self.updated_at),
        }


class TrustService:
    """Owns the trust state and answers the "may I?" questions for each area."""

    def __init__(self, project_root: Optional[str] = None) -> None:
        self._state = TrustState(root=project_root or "")
        self._root = project_root or ""

    # ------------------------------------------------------------ inspection

    @property
    def state(self) -> str:
        return self._state.state

    @property
    def epoch(self) -> int:
        return self._state.epoch

    @property
    def unmanaged(self) -> bool:
        return self._state.unmanaged

    def is_trusted(self) -> bool:
        return self._state.state == TRUSTED

    def payload(self) -> Dict[str, Any]:
        return self._state.payload()

    def can_read_project(self) -> bool:
        return self.is_trusted()

    def can_execute(self) -> bool:
        return self.is_trusted()

    def can_auto_command(self) -> bool:
        """Automatic command execution exists only in a trusted workspace."""
        return self.is_trusted() and not self._state.unmanaged

    def can_load_project_assets(self) -> bool:
        """Skills, teams, memory instructions and project MCP configuration."""
        return self.is_trusted()

    def can_index(self) -> bool:
        return self.is_trusted()

    def can_inline_complete(self) -> bool:
        return self.is_trusted()

    # -------------------------------------------------------------- mutation

    def mark_unmanaged(self) -> None:
        """No trust contract on the wire: chat yes, automatic authority no."""
        self._state.unmanaged = True
        if self._state.state != TRUSTED:
            self._state.state = RESTRICTED

    def apply(self, params: Dict[str, Any]) -> Dict[str, Any]:
        """Handle ``workspace/trust`` from the host shell."""
        state = str(params.get("state") or "").strip().lower()
        if state not in (RESTRICTED, TRUSTED, REVOKED):
            return {"accepted": False, "reason": "unknown state", **self.payload()}
        try:
            epoch = int(params.get("epoch") or 0)
        except (TypeError, ValueError):
            return {"accepted": False, "reason": "invalid epoch", **self.payload()}
        if epoch < self._state.epoch:
            # An older epoch cannot revive a newer decision.
            return {"accepted": False, "reason": "stale epoch", **self.payload()}
        root = str(params.get("root") or self._root or "")
        if state == TRUSTED and root and self._root and root != self._root:
            return {"accepted": False, "reason": "root mismatch", **self.payload()}
        previous = self._state.state
        self._state = TrustState(state=state, epoch=epoch, root=root,
                                 unmanaged=self._state.unmanaged)
        self._root = root or self._root
        if state != previous:
            LOGGER.info("workspace trust %s -> %s (epoch %d)", previous, state, epoch)
        return {"accepted": True, **self.payload()}

    def revoke(self, params: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        """Stop new operations, invalidate grants, disconnect project MCP."""
        epoch = self._state.epoch + 1
        self._state = TrustState(state=REVOKED, epoch=epoch, root=self._root,
                                 unmanaged=self._state.unmanaged)
        LOGGER.info("workspace trust revoked (epoch %d)", epoch)
        return {"accepted": True, **self.payload()}

    # --------------------------------------------------------------- guards

    def require(self, area: str, detail: str = "") -> None:
        """Raise ``TRUST_REQUIRED`` when the area is not allowed right now."""
        # Store the *check*, then call it: a mapping of results would evaluate
        # every method eagerly, and a mapping of bound methods is always truthy.
        # 存检查函数再调用：存方法对象永远是真值，等于从不拦截。
        check = {
            "chat": self.can_read_project,
            "read": self.can_read_project,
            "index": self.can_index,
            "inline": self.can_inline_complete,
            "assets": self.can_load_project_assets,
            "execute": self.can_execute,
        }.get(area, self.is_trusted)
        if check():
            return
        reason = {
            RESTRICTED: "当前工作区处于受限模式（未授予信任）。",
            REVOKED: "工作区信任已被撤销。",
        }.get(self._state.state, "工作区未受信任。")
        raise TrustRequired(reason + (detail or "") +
                            "请在 IDE 中授予项目信任后重试；现有的本地历史与变更核对仍可使用。")


__all__ = [
    "RESTRICTED", "REVOKED", "TRUSTED", "TRUST_CAPABILITY",
    "TrustRequired", "TrustService", "TrustState",
]
