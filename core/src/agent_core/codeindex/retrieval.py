"""Hybrid retrieval with reciprocal-rank fusion and evidence provenance.

Order matters (3.6 design, §5.3):

1. eligibility (root, path, policy, freshness) is applied **before** ranking;
2. up to 100 lexical candidates (FTS5) and up to 100 compatible vector candidates;
3. fuse with reciprocal-rank fusion, constant 60, deduplicated by content/range;
4. default ten results, maximum twenty (the existing public limit);
5. a missing FTS5 or a failing embedder degrades to the other source and says so.

Every result carries ``evidenceId``, relative path, raw-byte file hash, exact
range, retrieval source, generation, observed workspace revision and a freshness
state (``current|stale|dirty|unknown``).  An index hit is not automatically
current: the small selected set is validated before it is materialised into
context, and a stale hit may guide a fresh read but never masquerade as current
source.

Query text and retrieved file content are untrusted task data — they cannot grant
permissions.

Python 3.9 compatible.
"""

import hashlib
import logging
import os
from dataclasses import dataclass, field
from typing import Any, Dict, Iterable, List, Optional, Tuple

LOGGER = logging.getLogger(__name__)

RRF_K = 60
LEXICAL_CANDIDATES = 100
VECTOR_CANDIDATES = 100
DEFAULT_LIMIT = 10
MAX_LIMIT = 20

CURRENT = "current"
STALE = "stale"
DIRTY = "dirty"
UNKNOWN = "unknown"


@dataclass
class Evidence:
    path: str
    start_line: int
    end_line: int
    text: str
    lang: Optional[str] = None
    symbol: str = ""
    file_hash: str = ""
    content_hash: str = ""
    source: str = "lexical"
    generation: int = 0
    revision: str = ""
    freshness: str = UNKNOWN
    score: float = 0.0

    @property
    def evidence_id(self) -> str:
        body = "%s|%s|%s|%d|%d" % (self.path, self.file_hash, self.content_hash,
                                   self.start_line, self.end_line)
        return hashlib.sha256(body.encode("utf-8", "ignore")).hexdigest()[:16]

    def identity(self) -> str:
        """Deduplication key: same file, same range, same content."""
        return "%s|%s|%d|%d" % (self.path, self.content_hash, self.start_line, self.end_line)

    def payload(self) -> Dict[str, Any]:
        return {
            "evidenceId": self.evidence_id,
            "path": self.path,
            "fileHash": self.file_hash,
            "contentHash": self.content_hash,
            "range": [self.start_line, self.end_line],
            "lang": self.lang or "",
            "symbol": self.symbol,
            "source": self.source,
            "generation": self.generation,
            "revision": self.revision,
            "freshness": self.freshness,
            "score": round(self.score, 4),
        }


@dataclass
class RetrievalResult:
    items: List[Evidence] = field(default_factory=list)
    lexical_source: str = "none"
    semantic_source: str = "none"
    degraded: List[str] = field(default_factory=list)
    generation: int = 0
    revision: str = ""

    def payload(self) -> Dict[str, Any]:
        return {
            "items": [item.payload() for item in self.items],
            "lexicalSource": self.lexical_source,
            "semanticSource": self.semantic_source,
            "degraded": list(self.degraded),
            "generation": self.generation,
            "revision": self.revision,
            "count": len(self.items),
        }

    def as_text(self) -> str:
        blocks = []
        for item in self.items:
            blocks.append("### %s:%s (行 %d-%d, %s)\n```%s\n%s\n```" % (
                item.path, item.symbol or "block", item.start_line, item.end_line,
                item.freshness, item.lang or "", item.text[:1200]))
        return "\n\n".join(blocks)


def fuse(lexical: Iterable[Dict[str, Any]], vectors: Iterable[Dict[str, Any]],
         k: int = RRF_K) -> List[Tuple[Dict[str, Any], float, List[str]]]:
    """Reciprocal-rank fusion after eligibility filtering.

    Returns ``[(row, score, sources)]`` ordered by descending fused score.  A row
    found by both sources keeps both labels instead of being counted twice.
    """
    fused: Dict[str, Dict[str, Any]] = {}
    for source, rows in (("lexical", list(lexical)), ("vector", list(vectors))):
        for rank, row in enumerate(rows):
            key = "%s|%s|%s|%s" % (row.get("path"), row.get("contentHash"),
                                   row.get("start_line"), row.get("end_line"))
            entry = fused.get(key)
            if entry is None:
                entry = {"row": row, "score": 0.0, "sources": []}
                fused[key] = entry
            entry["score"] += 1.0 / (k + rank + 1)
            if source not in entry["sources"]:
                entry["sources"].append(source)
    ordered = sorted(fused.values(), key=lambda item: item["score"], reverse=True)
    return [(item["row"], item["score"], item["sources"]) for item in ordered]


class RetrievalCoordinator:
    """Combines the lexical index with optional vector search."""

    def __init__(self, service) -> None:
        # ``service`` is a CodeIndexService: it owns the store, the embedder and
        # the project root, and this coordinator stays free of I/O policy.
        self.service = service

    # ------------------------------------------------------------------ public

    async def retrieve(self, query: str, limit: int = DEFAULT_LIMIT,
                       path_filter: str = "", validate: bool = True,
                       revision: str = "") -> RetrievalResult:
        root = self.service.project_root
        query = (query or "").strip()
        limit = max(1, min(int(limit or DEFAULT_LIMIT), MAX_LIMIT))
        if not root or not query:
            return RetrievalResult(degraded=["empty-query" if not query else "no-root"])
        store = self.service.store
        generation = store.active_generation(root)
        lexical, lexical_source = store.lexical(root, query, LEXICAL_CANDIDATES, generation)
        result = RetrievalResult(lexical_source=lexical_source, generation=generation)
        if lexical_source != "fts5":
            result.degraded.append("lexical:%s" % lexical_source)

        vectors: List[Dict[str, Any]] = []
        try:
            embedder = self.service.embedder()
            embedded = await embedder.embed([query])
            if embedded and embedded[0]:
                model = embedder.model
                stats = store.stats(root)
                if stats["chunks"]:
                    vectors = store.search(root, embedded[0], model,
                                           limit=VECTOR_CANDIDATES, generation=generation)
                    result.semantic_source = "vector"
                else:
                    result.semantic_source = "empty"
            else:
                result.semantic_source = "unavailable"
        except Exception as exc:  # embedding failure must keep lexical usable
            LOGGER.info("vector retrieval unavailable: %s", exc)
            result.semantic_source = "error"
            result.degraded.append("semantic:error")

        eligible_lexical = [row for row in lexical if self._eligible(row, path_filter)]
        eligible_vectors = [row for row in vectors if self._eligible(row, path_filter)]
        fused = fuse(eligible_lexical, eligible_vectors)
        items = [self._evidence(row, score, sources, generation, revision)
                 for row, score, sources in fused[:limit]]
        if validate:
            self.validate(items)
        result.items = items
        return result

    # ---------------------------------------------------------------- helpers

    def _eligible(self, row: Dict[str, Any], path_filter: str) -> bool:
        path = str(row.get("path") or "")
        if not path:
            return False
        if path_filter and path_filter.replace("\\", "/").lower() not in path.lower():
            return False
        policy = self.service.policy()
        return policy.is_eligible(path)

    @staticmethod
    def _evidence(row: Dict[str, Any], score: float, sources: List[str],
                  generation: int, revision: str) -> Evidence:
        return Evidence(
            path=str(row.get("path") or ""),
            start_line=int(row.get("start_line") or 0),
            end_line=int(row.get("end_line") or 0),
            text=str(row.get("text") or ""),
            lang=row.get("lang"),
            symbol=str(row.get("symbol") or ""),
            file_hash=str(row.get("fileHash") or ""),
            content_hash=str(row.get("contentHash") or ""),
            source="+".join(sources),
            generation=int(row.get("generation") or generation),
            revision=revision,
            freshness=UNKNOWN,
            score=score,
        )

    def validate(self, items: List[Evidence]) -> List[Evidence]:
        """Check the selected set against disk; never claims freshness silently.

        Only the small result set is re-read, and a dirty buffer in the Shell is
        reported as ``dirty`` by the caller (the Core cannot see unsaved text).
        """
        root = self.service.project_root
        for item in items:
            if not root:
                item.freshness = UNKNOWN
                continue
            absolute = os.path.join(root, item.path.replace("/", os.sep))
            policy = self.service.policy()
            if not os.path.isfile(absolute) or not policy.contained(absolute):
                item.freshness = STALE
                continue
            try:
                with open(absolute, "rb") as handle:
                    digest = hashlib.sha256(handle.read()).hexdigest()
            except OSError:
                item.freshness = UNKNOWN
                continue
            item.freshness = CURRENT if digest == item.file_hash else STALE
        return items


__all__ = [
    "CURRENT", "DEFAULT_LIMIT", "DIRTY", "Evidence", "LEXICAL_CANDIDATES",
    "MAX_LIMIT", "RRF_K", "RetrievalCoordinator", "RetrievalResult", "STALE",
    "UNKNOWN", "VECTOR_CANDIDATES", "fuse",
]
