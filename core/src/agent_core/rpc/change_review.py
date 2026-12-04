"""变更摘要同步：整页暂存、末页替换、版本防回退与启动前核对。"""

import copy
import hashlib
import json
import time
from typing import Any, Dict

from agent_core.agent.change_summary import (
    MAX_ITEMS, MAX_PAGE_ITEMS, REVIEW_CAPABILITY, fields, normalize_summary, number, require, text,
)
from agent_core.protocol import RpcError


class ChangeSummaries:
    def __init__(self, sessions, capabilities, clock=time.monotonic) -> None:
        self.sessions = sessions
        self.capabilities = capabilities
        self.clock = clock
        self.pending: Dict[str, Dict[str, Any]] = {}
        self.ready = set()
        self.completed: Dict[str, Dict[str, Any]] = {}

    def reset(self) -> None:
        self.pending.clear()
        self.ready.clear()
        self.completed.clear()

    def _expire(self) -> None:
        for session_id, item in list(self.pending.items()):
            if self.clock() - item["started"] > 120:
                self.pending.pop(session_id)
                self.ready.discard(session_id)

    def require_ready(self, session_id: str, revision: Any = None) -> None:
        self._expire()
        session = self.sessions.get_or_create(session_id)
        if session.review_error or session_id not in self.ready or session_id in self.pending:
            raise RpcError("REVIEW_SYNC_REQUIRED", "请先完成本地变更账本的摘要核对。")
        if revision is not None and (not number(revision) or revision != session.review_summary["revision"]):
            raise RpcError("STALE_REVIEW_REVISION", "变更摘要已更新，请同步后重新发送。")

    def receive(self, method: str, params: Dict[str, Any]) -> Dict[str, Any]:
        require(REVIEW_CAPABILITY in self.capabilities(), "双方未协商变更审阅能力。")
        require(method in ("changes/update", "changes/snapshot"))
        require(isinstance(params, dict) and text(params.get("sessionId")))
        self._expire()
        session_id = params["sessionId"]
        try:
            return self._snapshot(params) if method == "changes/snapshot" else self._update(params)
        except RpcError:
            # 无效新消息不能留下“已同步”标记；已有完整摘要和原始账本不变。
            self.ready.discard(session_id)
            self.pending.pop(session_id, None)
            self.completed.pop(session_id, None)
            raise

    def _current(self, session_id: str):
        return self.sessions.get_or_create(session_id).review_summary

    def _snapshot(self, p: Dict[str, Any]) -> Dict[str, Any]:
        fields(p, {"sessionId", "snapshotId", "revision", "page", "last", "changeSets", "changes"})
        require(text(p["snapshotId"]) and number(p["revision"]) and number(p["page"])
                and p["page"] < MAX_ITEMS and type(p["last"]) is bool)
        require(isinstance(p["changeSets"], list) and isinstance(p["changes"], list)
                and len(p["changeSets"]) + len(p["changes"]) <= MAX_PAGE_ITEMS)
        # 逐页形状校验不依赖其他页中的引用；最终仍进行完整关系校验。
        for row in p["changeSets"]:
            fields(row, {"id", "revision", "closed"})
            require(text(row["id"]) and number(row["revision"]) and row["revision"] <= p["revision"]
                    and type(row["closed"]) is bool)
        for row in p["changes"]:
            require(isinstance(row, dict) and text(row.get("changeSetId")))
            normalize_summary({"revision": p["revision"], "changeSets": [
                {"id": row["changeSetId"], "revision": p["revision"], "closed": False}], "changes": [row]})
        sid, revision = p["sessionId"], p["revision"]
        current = self._current(sid)
        stream = self.pending.get(sid)
        floor = max(current["revision"] if current else -1, stream["revision"] if stream else -1)
        if revision < floor:
            return {"received": False, "reason": "STALE_REVISION"}
        digest = hashlib.sha256(json.dumps(p, sort_keys=True, ensure_ascii=True).encode("utf-8")).hexdigest()
        completed = self.completed.get(sid)
        if completed and completed["snapshotId"] == p["snapshotId"]:
            require(revision == completed["revision"] and p["page"] < len(completed["pages"])
                    and completed["pages"][p["page"]] == digest, "已完成的快照页内容不同。")
            return {"received": True, "complete": True, "revision": revision}
        if stream is not None and stream["snapshotId"] != p["snapshotId"] and revision == stream["revision"]:
            # 相同版本的新快照只能从第一页开始，旧流不能继续拼接进来。
            require(p["page"] == 0, "快照流不匹配，请重新同步。")
        if stream is None or stream["snapshotId"] != p["snapshotId"]:
            require(p["page"] == 0, "缺少快照第一页。")
            require(len(self.pending) < 128 or sid in self.pending, "同时同步的会话过多。")
            stream = {"snapshotId": p["snapshotId"], "revision": revision, "pages": [],
                      "changeSets": [], "changes": [], "started": self.clock()}
            self.pending[sid] = stream
        require(stream["revision"] == revision, "同一快照的版本不能变化。")
        if p["page"] < len(stream["pages"]):
            require(stream["pages"][p["page"]] == digest, "重复快照页内容不同。")
            return {"received": True, "complete": False}
        require(p["page"] == len(stream["pages"]), "快照页不连续。")
        require(p["last"] or bool(p["changeSets"] or p["changes"]), "非末页不能为空。")
        require(len(stream["changeSets"]) + len(stream["changes"]) + len(p["changeSets"]) + len(p["changes"]) <= MAX_ITEMS)
        stream["pages"].append(digest)
        stream["changeSets"].extend(copy.deepcopy(p["changeSets"]))
        stream["changes"].extend(copy.deepcopy(p["changes"]))
        if not p["last"]:
            return {"received": True, "complete": False}
        summary = normalize_summary({"revision": revision, "changeSets": stream["changeSets"], "changes": stream["changes"]})
        if current and revision == current["revision"]:
            require(current == summary, "相同版本的完整摘要不一致。")
        if current:
            self._check_transitions(current, summary)
        self._commit(sid, summary)
        self.completed[sid] = {"snapshotId": p["snapshotId"], "revision": revision, "pages": stream["pages"]}
        return {"received": True, "complete": True, "revision": revision}

    def _update(self, p: Dict[str, Any]) -> Dict[str, Any]:
        fields(p, {"sessionId", "revision", "changeSetId", "changeSetRevision", "closed", "changes"})
        require(text(p["changeSetId"]) and number(p["revision"]) and number(p["changeSetRevision"])
                and p["changeSetRevision"] <= p["revision"] and type(p["closed"]) is bool
                and isinstance(p["changes"], list) and 0 < len(p["changes"]) <= MAX_PAGE_ITEMS)
        sid = p["sessionId"]
        current = self._current(sid)
        if current and p["revision"] < current["revision"]:
            return {"received": False, "reason": "STALE_REVISION"}
        self.require_ready(sid)
        delta = normalize_summary({"revision": p["revision"], "changeSets": [
            {"id": p["changeSetId"], "revision": p["changeSetRevision"], "closed": p["closed"]}], "changes": p["changes"]})
        sets = {s["id"]: s for s in current["changeSets"]}
        changes = {c["id"]: c for c in current["changes"]}
        prior_set = sets.get(p["changeSetId"])
        next_set = delta["changeSets"][0]
        if prior_set:
            require(next_set["revision"] >= prior_set["revision"] and (not prior_set["closed"] or next_set["closed"]))
            if next_set["revision"] == prior_set["revision"]:
                require(next_set == prior_set)
        sets[p["changeSetId"]] = next_set
        for change in delta["changes"]:
            previous = changes.get(change["id"])
            if previous:
                require(previous["changeSetId"] == change["changeSetId"] and previous["path"] == change["path"]
                        and change["revision"] >= previous["revision"])
                if change["revision"] == previous["revision"]:
                    require(change == previous)
                if previous["status"] in ("kept", "undone", "net_zero"):
                    require(change == previous, "已终结记录不能重新打开。")
            changes[change["id"]] = change
        summary = normalize_summary({"revision": p["revision"], "changeSets": list(sets.values()), "changes": list(changes.values())})
        if p["revision"] == current["revision"]:
            require(summary == current, "相同版本的增量摘要不一致。")
        self._commit(sid, summary)
        return {"received": True, "complete": True, "revision": summary["revision"]}

    @staticmethod
    def _check_transitions(current: Dict[str, Any], summary: Dict[str, Any]) -> None:
        old_sets = {s["id"]: s for s in current["changeSets"]}
        for row in summary["changeSets"]:
            prior = old_sets.get(row["id"])
            if prior:
                require(row["revision"] >= prior["revision"] and (not prior["closed"] or row["closed"]))
                if row["revision"] == prior["revision"]:
                    require(row == prior)
        old_changes = {c["id"]: c for c in current["changes"]}
        for row in summary["changes"]:
            prior = old_changes.get(row["id"])
            if prior:
                require(row["revision"] >= prior["revision"] and row["path"] == prior["path"]
                        and row["changeSetId"] == prior["changeSetId"])
                if row["revision"] == prior["revision"] or prior["status"] in ("kept", "undone", "net_zero"):
                    require(row == prior, "记录版本或终态发生回退。")

    def _commit(self, session_id: str, summary: Dict[str, Any]) -> None:
        self.sessions.set_review_summary(session_id, summary)
        self.pending.pop(session_id, None)
        self.ready.add(session_id)

    def forget(self, session_id: str) -> None:
        self.pending.pop(session_id, None)
        self.ready.discard(session_id)
        self.completed.pop(session_id, None)
