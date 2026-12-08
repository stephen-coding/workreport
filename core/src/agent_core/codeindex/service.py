"""Semantic code index: bounded build, atomic generations and retrieval tools.

The index lives in ``<data-dir>/code_index.db`` next to the memory database and
is scoped per project root, so several projects can share one Core data dir.

3.6 changes:

* discovery goes through :class:`agent_core.codeindex.policy.IgnorePolicy`, so an
  excluded file never reaches an embedding request;
* hashing is over **raw bytes**, with BOM UTF-16/GBK decoding and an explicit
  report for files that cannot be decoded (no silent byte dropping);
* a full rebuild or a model switch writes a **staging generation** and publishes
  it atomically; the active index keeps serving until then;
* retrieval is hybrid (see :mod:`agent_core.codeindex.retrieval`) and every hit
  carries provenance plus a freshness state.
"""

import asyncio
import hashlib
import logging
import os
from typing import Any, Callable, Dict, List, Optional

from agent_core.codeindex.chunker import chunk_file, is_indexable
from agent_core.codeindex.embeddings import Embedder
from agent_core.codeindex.policy import IgnorePolicy, iter_eligible
from agent_core.codeindex.retrieval import RetrievalCoordinator, RetrievalResult
from agent_core.codeindex.store import CodeStore
from agent_core.protocol import ChatConfig, ErrorCode, RpcError, ToolCall, ToolDef, ToolResult
from agent_core.tools.registry import ToolRegistry

LOGGER = logging.getLogger(__name__)

TOOL_OUTPUT_CHARS = 1200
MAX_FILE_BYTES = 400 * 1024
DEFAULT_MAX_FILES = 50000
EMBED_BATCH = 16

INDEX_TOOLS: List[ToolDef] = [
    ToolDef(
        name="semantic_search",
        description=(
            "混合检索代码库（FTS5 词法 + embedding 向量，RRF 融合）。每条结果带 evidenceId、"
            "文件原始字节哈希、精确行范围与 freshness（current/stale/dirty/unknown）。"
            "stale 结果只能用来定位，必须重新 read_file 后才能当作当前代码引用。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "自然语言或代码片段"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 20,
                          "description": "返回条数，默认 6"},
                "path_filter": {"type": "string",
                                "description": "只返回路径包含该子串的代码块"},
            },
            "required": ["query"],
        },
        permission="auto",
        remote=False,
    ),
    ToolDef(
        name="build_index",
        description=(
            "构建/增量更新语义索引。修改过多文件后可调用；full=true 会写入新的代际并在成功后"
            "原子发布（旧索引在此之前持续可用）。返回文件数、代码块数、代际与覆盖是否完整。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "full": {"type": "boolean", "description": "是否全量重建，默认 false"},
            },
            "required": [],
        },
        permission="auto",
        remote=False,
    ),
]


def decode_bytes(data: bytes) -> Optional[str]:
    """Decode supported encodings; ``None`` means "report, do not guess"."""
    if not data:
        return ""
    if data.startswith(b"\xef\xbb\xbf"):
        try:
            return data.decode("utf-8-sig")
        except UnicodeDecodeError:
            return None
    if data.startswith(b"\xff\xfe") or data.startswith(b"\xfe\xff"):
        try:
            return data.decode("utf-16")
        except UnicodeDecodeError:
            return None
    if b"\x00" in data[:4096]:
        return None
    for encoding in ("utf-8", "gbk"):
        try:
            return data.decode(encoding)
        except UnicodeDecodeError:
            continue
    return None


class CodeIndexService:
    def __init__(self, project_root: Optional[str], data_dir: str,
                 get_config: Callable[[], ChatConfig]) -> None:
        self.project_root = project_root
        self.data_dir = data_dir
        self.get_config = get_config
        os.makedirs(data_dir, exist_ok=True)
        self.store = CodeStore(os.path.join(data_dir, "code_index.db"))
        self.retrieval = RetrievalCoordinator(self)
        self._lock: Optional[asyncio.Lock] = None
        self._building = False
        self._policy: Optional[IgnorePolicy] = None
        self._coverage: Dict[str, Any] = {}
        self._undecodable: List[str] = []
        # Host-installed gate: returns a reason when indexing/searching must not
        # run (restricted workspace).  A callback keeps trust state out of here.
        # 宿主注入的门禁：返回理由则拒绝建索引/检索（受限工作区）。
        self._trust_gate: Optional[Callable[[], Optional[str]]] = None

    def set_trust_gate(self, gate: Optional[Callable[[], Optional[str]]]) -> None:
        self._trust_gate = gate

    def _blocked(self) -> Optional[str]:
        gate = self._trust_gate
        if gate is None:
            return None
        try:
            return gate()
        except Exception:  # pragma: no cover - a broken gate must not open
            LOGGER.exception("trust gate failed; treating the index as blocked")
            return "工作区信任状态不可用，已暂停索引。"

    def set_project_root(self, project_root: Optional[str]) -> None:
        if project_root and project_root != self.project_root:
            self.project_root = project_root
            self._policy = None

    # ---------------------------------------------------------------- helpers

    def _config(self) -> ChatConfig:
        return self.get_config()

    def _embedder(self) -> Embedder:
        config = self._config()
        return Embedder(config, getattr(config, "embedding_model", "") or "")

    def embedder(self) -> Embedder:
        """Public accessor used by the retrieval coordinator and by tests."""
        return self._embedder()

    def policy(self) -> IgnorePolicy:
        """Cached discovery policy; user rules come from ``.agentignore``."""
        if self._policy is None:
            self._policy = IgnorePolicy(self.project_root)
        return self._policy

    def refresh_policy(self) -> IgnorePolicy:
        self._policy = None
        return self.policy()

    def embedding_profile(self) -> str:
        """Identity of the vector profile; API keys are never part of metadata."""
        config = self._config()
        try:
            embedder = self.embedder()
            model = embedder.model
        except Exception:
            model = ""
        base = (getattr(config, "base_url", "") or "").rstrip("/").lower()
        body = "|".join((base, getattr(config, "provider", "") or "", model,
                         "v1", "l2", "chunker-2"))
        return hashlib.sha256(body.encode("utf-8", "ignore")).hexdigest()[:16]

    def status(self) -> Dict[str, Any]:
        stats = self.store.stats(self.project_root or "")
        stats["building"] = self._building
        stats["root"] = self.project_root or ""
        stats["coverage"] = dict(self._coverage)
        stats["undecodable"] = list(self._undecodable[:20])
        stats["policy"] = self.policy().summary()
        stats["generations"] = self.store.generations(self.project_root or "")
        stats["profileDigest"] = self.embedding_profile()
        return stats

    def _max_files(self) -> int:
        try:
            return max(1, int(getattr(self._config(), "index_max_files", DEFAULT_MAX_FILES)))
        except (TypeError, ValueError):
            return DEFAULT_MAX_FILES

    # ------------------------------------------------------------------ build

    async def build(self, full: bool = False,
                    progress: Optional[Callable[[int, int, str], None]] = None) -> Dict[str, Any]:
        blocked = self._blocked()
        if blocked:
            raise RpcError(ErrorCode.TRUST_REQUIRED, blocked)
        root = self.project_root
        if not root or not os.path.isdir(root):
            raise RpcError(ErrorCode.PROTOCOL_ERROR, "未绑定项目根目录，无法构建索引")
        if self._lock is None:
            self._lock = asyncio.Lock()
        async with self._lock:
            self._building = True
            try:
                embedder = self.embedder()
                model = embedder.model
                if not model:
                    raise RpcError(ErrorCode.PROTOCOL_ERROR,
                                   "未配置 Embedding 模型（设置页 → 语义索引）")
                profile = self.embedding_profile()
                stored = self.store.stats(root)
                model_changed = bool(stored["chunks"]) and (
                    stored["model"] != model or stored["profileDigest"] not in ("", profile))
                staging = bool(full) or model_changed or not stored["generation"]
                # A full rebuild or a model switch never clears the active index
                # first: it builds beside it and publishes atomically.
                generation = (self.store.begin_staging(root, profile) if staging
                              else self.store.active_generation(root))

                files, coverage = iter_eligible(root, is_indexable, self.policy(),
                                               max_files=self._max_files(),
                                               max_bytes=MAX_FILE_BYTES)
                self._coverage = dict(coverage)
                self._coverage["eligible"] = len(files)
                self._undecodable = []
                base_hashes = {} if staging else self.store.file_hashes(root, generation)
                pending = []
                for relative in files:
                    absolute = os.path.join(root, relative.replace("/", os.sep))
                    try:
                        with open(absolute, "rb") as handle:
                            data = handle.read(MAX_FILE_BYTES + 1)
                    except OSError:
                        self._undecodable.append(relative)
                        continue
                    digest = hashlib.sha256(data).hexdigest()
                    if base_hashes.get(relative) == digest:
                        continue
                    content = decode_bytes(data)
                    if content is None:
                        # Report rather than silently drop the bytes.
                        self._undecodable.append(relative)
                        continue
                    pending.append((relative, content, digest))

                try:
                    self.store.prune(root, files, generation)
                    embedded_chunks = 0
                    for index, (relative, content, digest) in enumerate(pending, start=1):
                        chunks = chunk_file(relative, content)
                        if not chunks:
                            self.store.replace_file(root, relative, digest, None, [], [],
                                                    model, generation)
                        else:
                            vectors: List[List[float]] = []
                            for start in range(0, len(chunks), EMBED_BATCH):
                                batch = chunks[start:start + EMBED_BATCH]
                                vectors.extend(await embedder.embed(
                                    [chunk.embed_text for chunk in batch]))
                            if len(vectors) != len(chunks):
                                raise RpcError(ErrorCode.INTERNAL_ERROR,
                                               "embedding 批次长度不一致，已放弃本次发布")
                            embedded_chunks += self.store.replace_file(
                                root, relative, digest, chunks[0].lang, chunks, vectors,
                                model, generation)
                        if progress is not None:
                            progress(index, len(pending), relative)
                    if staging:
                        self.store.publish(root, generation, profile)
                except Exception:
                    if staging:
                        self.store.discard(root, generation)
                    raise

                stats = self.store.stats(root)
                stats.update({"root": root, "scanned": len(files),
                              "changed": len(pending), "embeddedChunks": embedded_chunks,
                              "coverage": dict(coverage),
                              "undecodable": list(self._undecodable[:20]),
                              "degraded": ["undecodable:%d" % len(self._undecodable)]
                              if self._undecodable else []})
                LOGGER.info("code index built: %s files=%s chunks=%s gen=%s",
                            root, stats["files"], stats["chunks"], stats["generation"])
                return stats
            finally:
                self._building = False

    # ----------------------------------------------------------------- search

    async def search_detailed(self, query: str, limit: int = 6,
                              path_filter: str = "") -> RetrievalResult:
        blocked = self._blocked()
        if blocked:
            raise RpcError(ErrorCode.TRUST_REQUIRED, blocked)
        return await self.retrieval.retrieve(query, limit=limit, path_filter=path_filter)

    async def search(self, query: str, limit: int = 6,
                     path_filter: str = "") -> List[Dict[str, Any]]:
        result = await self.search_detailed(query, limit=limit, path_filter=path_filter)
        return [item.payload() | {"text": item.text} for item in result.items]

    # ------------------------------------------------------------------ tools

    def register_tools(self, registry: ToolRegistry) -> None:
        handlers = {
            "semantic_search": self._search_handler,
            "build_index": self._build_handler,
        }
        for tool_def in INDEX_TOOLS:
            registry.register(tool_def, handlers.get(tool_def.name))

    async def _search_handler(self, call: ToolCall) -> ToolResult:
        args: Dict[str, Any] = call.arguments or {}
        query = str(args.get("query") or "").strip()
        if not query:
            return ToolResult(tool_call_id=call.id, ok=False, error="query 不能为空")
        try:
            result = await self.search_detailed(query, int(args.get("limit") or 6),
                                                str(args.get("path_filter") or ""))
        except RpcError as exc:
            return ToolResult(tool_call_id=call.id, ok=False, error=str(exc))
        if not result.items:
            stats = self.store.stats(self.project_root or "")
            if not stats["chunks"]:
                return ToolResult(tool_call_id=call.id, ok=True,
                                  content="（语义索引为空，先调用 build_index 建立索引）")
            return ToolResult(tool_call_id=call.id, ok=True, content="（没有匹配的代码块）")
        header = ("检索：词法=%s 向量=%s 代际=%s"
                  % (result.lexical_source, result.semantic_source, result.generation))
        if result.degraded:
            header += " 降级=%s" % ",".join(result.degraded)
        return ToolResult(tool_call_id=call.id, ok=True, content=header + "\n\n" + result.as_text())

    async def _build_handler(self, call: ToolCall) -> ToolResult:
        args: Dict[str, Any] = call.arguments or {}
        try:
            stats = await self.build(full=bool(args.get("full")))
        except RpcError as exc:
            return ToolResult(tool_call_id=call.id, ok=False, error=str(exc))
        coverage = stats.get("coverage") or {}
        suffix = ""
        if coverage.get("truncated"):
            suffix = "（达到文件上限，覆盖不完整）"
        return ToolResult(tool_call_id=call.id, ok=True, content=(
            "索引已更新：%s 个文件 / %s 个代码块，模型 %s，代际 %s，扫描 %s 个文件，"
            "本次更新 %s 个%s"
            % (stats["files"], stats["chunks"], stats["model"], stats["generation"],
               stats["scanned"], stats["changed"], suffix)))


def _read_text(path: str) -> Optional[str]:
    try:
        with open(path, "rb") as handle:
            return decode_bytes(handle.read(MAX_FILE_BYTES + 1))
    except OSError:
        return None
