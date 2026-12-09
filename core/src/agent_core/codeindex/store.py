"""SQLite storage for code chunks with atomic index generations.

Vectors are normalised float32 blobs; ranking is a brute-force dot product over
the rows of the active generation.  ``numpy`` is used when available, with a pure
Python fallback so the packaged Core keeps working without extra dependencies.

Generation model (3.6 design, §5.2):

* a build writes a **staging** generation; the active one keeps serving reads;
* publication is a single metadata update, so a failed or partial rebuild leaves
  the previous generation usable instead of an empty index;
* when the embedding profile changes, old vectors stop being eligible for the new
  query profile; lexical chunks remain usable while staging builds;
* lexical chunks are independently queryable, and every chunk carries the raw
  byte hash of its file plus its own content hash so retrieval evidence can name
  exactly what it returned.

Python 3.9 compatible.
"""

import array
import hashlib
import logging
import math
import sqlite3
import time
from typing import Dict, List, Optional, Sequence, Tuple

LOGGER = logging.getLogger(__name__)

try:  # pragma: no cover - depends on the runtime environment
    import numpy as _np
except Exception:  # ImportError / broken wheel
    _np = None

# The ``code_files`` shape is needed twice — for a fresh database and for the
# 3.4 rebuild — so it lives in one template that cannot drift from either use.
_CODE_FILES_SCHEMA = """CREATE TABLE IF NOT EXISTS {name} (
  project_path TEXT NOT NULL,
  path TEXT NOT NULL,
  file_hash TEXT NOT NULL,
  generation INTEGER NOT NULL DEFAULT 1,
  updated_at INTEGER,
  PRIMARY KEY (project_path, path, generation)
)"""

# Compared with ``PRAGMA table_info`` order, so the list must match the DDL.
_CODE_FILES_KEY = ["project_path", "path", "generation"]

SCHEMA = """
CREATE TABLE IF NOT EXISTS code_meta (
  project_path TEXT NOT NULL,
  key TEXT NOT NULL,
  value TEXT NOT NULL DEFAULT '',
  PRIMARY KEY (project_path, key)
);
""" + _CODE_FILES_SCHEMA.format(name="code_files") + """;
CREATE TABLE IF NOT EXISTS code_chunks (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  project_path TEXT NOT NULL,
  path TEXT NOT NULL,
  lang TEXT,
  symbol TEXT NOT NULL DEFAULT '',
  start_line INTEGER NOT NULL,
  end_line INTEGER NOT NULL,
  file_hash TEXT NOT NULL,
  content_hash TEXT NOT NULL DEFAULT '',
  generation INTEGER NOT NULL DEFAULT 1,
  text TEXT NOT NULL,
  vector BLOB NOT NULL,
  dim INTEGER NOT NULL,
  model TEXT NOT NULL,
  updated_at INTEGER
);
CREATE TABLE IF NOT EXISTS code_generations (
  project_path TEXT NOT NULL,
  generation INTEGER NOT NULL,
  profile_digest TEXT NOT NULL DEFAULT '',
  state TEXT NOT NULL DEFAULT 'staging',
  created_at INTEGER,
  published_at INTEGER,
  PRIMARY KEY (project_path, generation)
);
"""

# Indexes reference ``generation``, so they are created only after ``_migrate``
# added that column to a 3.4 database; building them first fails with
# "no such column: generation".
INDEX_SCHEMA = """
CREATE INDEX IF NOT EXISTS idx_code_chunks_path ON code_chunks(project_path, path, generation);
CREATE INDEX IF NOT EXISTS idx_code_chunks_model ON code_chunks(project_path, model, generation);
"""

# FTS5 keeps lexical retrieval fast and bounded.  It is created separately so an
# sqlite build without FTS5 still opens the database (and reports the degraded
# lexical path instead of failing every search).
FTS_SCHEMA = """
CREATE VIRTUAL TABLE IF NOT EXISTS code_fts USING fts5(
  text, path UNINDEXED, chunk_id UNINDEXED, project_path UNINDEXED, generation UNINDEXED,
  tokenize='unicode61'
);
"""

GENERATION_STAGING = "staging"
GENERATION_ACTIVE = "active"
GENERATION_FAILED = "failed"


def normalize(vector: Sequence[float]) -> List[float]:
    norm = math.sqrt(sum(float(v) * float(v) for v in vector))
    if norm <= 0.0:
        return [0.0] * len(vector)
    return [float(v) / norm for v in vector]


def pack(vector: Sequence[float]) -> bytes:
    return array.array("f", normalize(vector)).tobytes()


def unpack(blob: bytes) -> List[float]:
    values = array.array("f")
    values.frombytes(blob)
    return list(values)


def content_hash(text: str) -> str:
    return hashlib.sha256((text or "").encode("utf-8", "ignore")).hexdigest()[:16]


class CodeStore:
    def __init__(self, db_path: str) -> None:
        self.db_path = db_path
        self._cache: Optional[Tuple[Tuple[str, str, int, int, int], object, List[dict]]] = None
        self.fts_available = False
        with self._connect() as connection:
            connection.executescript(SCHEMA)
            self._migrate(connection)
            connection.executescript(INDEX_SCHEMA)
            try:
                connection.executescript(FTS_SCHEMA)
                self.fts_available = True
            except sqlite3.Error:
                LOGGER.info("FTS5 unavailable; lexical retrieval degrades to literal matching")

    def _connect(self) -> sqlite3.Connection:
        connection = sqlite3.connect(self.db_path, timeout=10.0)
        connection.row_factory = sqlite3.Row
        return connection

    def _migrate(self, connection: sqlite3.Connection) -> None:
        """Bring a database written by 3.4 or earlier to the current schema."""
        for table, column, ddl in (
                ("code_files", "generation", "INTEGER NOT NULL DEFAULT 1"),
                ("code_chunks", "generation", "INTEGER NOT NULL DEFAULT 1"),
                ("code_chunks", "content_hash", "TEXT NOT NULL DEFAULT ''")):
            info = {row[1] for row in connection.execute("PRAGMA table_info(%s)" % table)}
            if column not in info:
                connection.execute("ALTER TABLE %s ADD COLUMN %s %s" % (table, column, ddl))
        # ``ALTER TABLE ADD COLUMN`` cannot widen a primary key, so a 3.4 table
        # keeps ``(project_path, path)`` and every later upsert fails with
        # "ON CONFLICT clause does not match any PRIMARY KEY".  Rebuild it.
        # 旧库的主键改不了，必须重建表；否则升级后的首次写入就报错。
        if self._primary_key(connection, "code_files") != _CODE_FILES_KEY:
            self._rebuild_code_files(connection)
        # Older rows have no generation recorded; they belong to generation 1.
        connection.execute(
            "INSERT OR IGNORE INTO code_meta(project_path, key, value) "
            "SELECT DISTINCT project_path, 'active_generation', '1' FROM code_files")

    @staticmethod
    def _primary_key(connection: sqlite3.Connection, table: str) -> List[str]:
        """Primary-key columns in declaration order (empty when there is none)."""
        rows = connection.execute("PRAGMA table_info(%s)" % table).fetchall()
        keyed = sorted((int(row[5] or 0), str(row[1])) for row in rows if int(row[5] or 0))
        return [name for _, name in keyed]

    def _rebuild_code_files(self, connection: sqlite3.Connection) -> None:
        """Recreate ``code_files`` with the three-column key, keeping the rows.

        Everything runs on the caller's connection, so a failure rolls the whole
        migration back and the old table (with its data) remains readable.
        整个迁移在调用方事务里，失败则回滚，旧表旧数据仍可读。
        """
        connection.execute("DROP TABLE IF EXISTS code_files_migrated")
        connection.execute(_CODE_FILES_SCHEMA.format(name="code_files_migrated"))
        connection.execute(
            "INSERT OR REPLACE INTO code_files_migrated"
            "(project_path, path, file_hash, generation, updated_at) "
            "SELECT project_path, path, file_hash, COALESCE(generation, 1), updated_at "
            "FROM code_files")
        connection.execute("DROP TABLE code_files")
        connection.execute("ALTER TABLE code_files_migrated RENAME TO code_files")
        LOGGER.info("code index: code_files rebuilt with (project_path, path, generation)")

    # -------------------------------------------------------------- generations

    def active_generation(self, project_path: str) -> int:
        with self._connect() as connection:
            row = connection.execute(
                "SELECT value FROM code_meta WHERE project_path=? AND key='active_generation'",
                (project_path,)).fetchone()
        try:
            return int(row["value"]) if row is not None else 0
        except (TypeError, ValueError):
            return 0

    def profile_digest(self, project_path: str) -> str:
        with self._connect() as connection:
            row = connection.execute(
                "SELECT value FROM code_meta WHERE project_path=? AND key='profile_digest'",
                (project_path,)).fetchone()
        return str(row["value"]) if row is not None else ""

    def begin_staging(self, project_path: str, profile_digest: str) -> int:
        """Allocate the next generation without touching the active one."""
        with self._connect() as connection:
            row = connection.execute(
                "SELECT MAX(generation) AS max_gen FROM code_generations WHERE project_path=?",
                (project_path,)).fetchone()
            current = int(row["max_gen"] or 0)
            generation = max(current + 1, self.active_generation(project_path) + 1, 2)
            connection.execute(
                "INSERT OR REPLACE INTO code_generations(project_path, generation, "
                "profile_digest, state, created_at) VALUES(?,?,?,?,?)",
                (project_path, generation, profile_digest, GENERATION_STAGING, int(time.time())))
        return generation

    def publish(self, project_path: str, generation: int, profile_digest: str = "") -> None:
        """Single metadata update; readers switch atomically to the new rows."""
        now = int(time.time())
        with self._connect() as connection:
            connection.execute(
                "INSERT OR REPLACE INTO code_meta(project_path, key, value) "
                "VALUES(?, 'active_generation', ?)", (project_path, str(generation)))
            if profile_digest:
                connection.execute(
                    "INSERT OR REPLACE INTO code_meta(project_path, key, value) "
                    "VALUES(?, 'profile_digest', ?)", (project_path, profile_digest))
            connection.execute(
                "UPDATE code_generations SET state=?, published_at=? "
                "WHERE project_path=? AND generation=?",
                (GENERATION_ACTIVE, now, project_path, generation))
            connection.execute(
                "UPDATE code_generations SET state='superseded' "
                "WHERE project_path=? AND generation != ? AND state='active'",
                (project_path, generation))
            # Old generations are dropped only *after* publication, so a failed
            # publish can never leave the project without a usable index.
            connection.execute(
                "DELETE FROM code_chunks WHERE project_path=? AND generation < ?",
                (project_path, generation))
            connection.execute(
                "DELETE FROM code_files WHERE project_path=? AND generation < ?",
                (project_path, generation))
            if self.fts_available:
                connection.execute(
                    "DELETE FROM code_fts WHERE project_path=? AND CAST(generation AS INTEGER) < ?",
                    (project_path, generation))
        self._cache = None

    def discard(self, project_path: str, generation: int) -> None:
        """Failed staging leaves usable lexical search and an explicit status."""
        with self._connect() as connection:
            connection.execute(
                "UPDATE code_generations SET state=? WHERE project_path=? AND generation=?",
                (GENERATION_FAILED, project_path, generation))
            connection.execute(
                "DELETE FROM code_chunks WHERE project_path=? AND generation=?",
                (project_path, generation))
            connection.execute(
                "DELETE FROM code_files WHERE project_path=? AND generation=?",
                (project_path, generation))
            if self.fts_available:
                connection.execute("DELETE FROM code_fts WHERE project_path=? AND generation=?",
                                   (project_path, generation))
        self._cache = None

    def generations(self, project_path: str) -> List[Dict[str, object]]:
        with self._connect() as connection:
            rows = connection.execute(
                "SELECT generation, profile_digest, state, created_at, published_at "
                "FROM code_generations WHERE project_path=? ORDER BY generation DESC LIMIT 10",
                (project_path,)).fetchall()
        return [dict(row) for row in rows]

    # ------------------------------------------------------------------ write

    def file_hashes(self, project_path: str, generation: Optional[int] = None) -> Dict[str, str]:
        target = self.active_generation(project_path) if generation is None else generation
        with self._connect() as connection:
            rows = connection.execute(
                "SELECT path, file_hash FROM code_files WHERE project_path=? AND generation=?",
                (project_path, target)).fetchall()
        return {row["path"]: row["file_hash"] for row in rows}

    def replace_file(self, project_path: str, path: str, file_hash: str,
                     lang: Optional[str], chunks: List[object],
                     vectors: List[List[float]], model: str,
                     generation: Optional[int] = None) -> int:
        target = self.active_generation(project_path) if generation is None else int(generation)
        now = int(time.time())
        rows = []
        for chunk, vector in zip(chunks, vectors):
            if not vector:
                continue
            rows.append((project_path, path, lang, chunk.symbol, chunk.start_line,
                         chunk.end_line, file_hash, content_hash(chunk.text), target,
                         chunk.text, pack(vector), len(vector), model, now))
        with self._connect() as connection:
            connection.execute(
                "DELETE FROM code_chunks WHERE project_path=? AND path=? AND generation=?",
                (project_path, path, target))
            connection.execute(
                "INSERT INTO code_files(project_path, path, file_hash, generation, updated_at) "
                "VALUES (?,?,?,?,?) ON CONFLICT(project_path, path, generation) "
                "DO UPDATE SET file_hash = excluded.file_hash, "
                "updated_at = excluded.updated_at",
                (project_path, path, file_hash, target, now))
            connection.executemany(
                "INSERT INTO code_chunks(project_path, path, lang, symbol, start_line, "
                "end_line, file_hash, content_hash, generation, text, vector, dim, model, "
                "updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", rows)
            if rows and self.fts_available:
                connection.execute(
                    "DELETE FROM code_fts WHERE project_path=? AND path=? AND generation=?",
                    (project_path, path, str(target)))
                connection.executemany(
                    "INSERT INTO code_fts(text, path, chunk_id, project_path, generation) "
                    "VALUES (?,?,?,?,?)",
                    [(chunk.text, path, "%s|%s" % (path, content_hash(chunk.text)),
                      project_path, str(target)) for chunk in chunks])
        self._cache = None
        return len(rows)

    def prune(self, project_path: str, keep_paths: Sequence[str],
              generation: Optional[int] = None) -> int:
        target = self.active_generation(project_path) if generation is None else generation
        keep = set(keep_paths)
        with self._connect() as connection:
            rows = connection.execute(
                "SELECT DISTINCT path FROM code_files WHERE project_path=? AND generation=?",
                (project_path, target)).fetchall()
            stale = [row["path"] for row in rows if row["path"] not in keep]
            for path in stale:
                connection.execute(
                    "DELETE FROM code_chunks WHERE project_path=? AND path=? AND generation=?",
                    (project_path, path, target))
                connection.execute(
                    "DELETE FROM code_files WHERE project_path=? AND path=? AND generation=?",
                    (project_path, path, target))
                if self.fts_available:
                    connection.execute(
                        "DELETE FROM code_fts WHERE project_path=? AND path=? AND generation=?",
                        (project_path, path, str(target)))
        if stale:
            self._cache = None
        return len(stale)

    def clear(self, project_path: str) -> None:
        with self._connect() as connection:
            connection.execute("DELETE FROM code_chunks WHERE project_path=?", (project_path,))
            connection.execute("DELETE FROM code_files WHERE project_path=?", (project_path,))
            connection.execute("DELETE FROM code_generations WHERE project_path=?", (project_path,))
            connection.execute(
                "DELETE FROM code_meta WHERE project_path=? AND key='active_generation'",
                (project_path,))
            if self.fts_available:
                connection.execute("DELETE FROM code_fts WHERE project_path=?", (project_path,))
        self._cache = None

    # ------------------------------------------------------------------- read

    def stats(self, project_path: str) -> Dict[str, object]:
        target = self.active_generation(project_path)
        with self._connect() as connection:
            row = connection.execute(
                "SELECT COUNT(*) AS chunks, COUNT(DISTINCT path) AS files, "
                "MAX(dim) AS dim, MAX(updated_at) AS updated_at, MAX(model) AS model "
                "FROM code_chunks WHERE project_path=? AND generation=?",
                (project_path, target)).fetchone()
            files = connection.execute(
                "SELECT COUNT(*) AS total FROM code_files WHERE project_path=? AND generation=?",
                (project_path, target)).fetchone()
        return {
            "chunks": int(row["chunks"] or 0),
            "files": int(files["total"] or 0),
            "dim": int(row["dim"] or 0),
            "model": row["model"] or "",
            "updatedAt": int(row["updated_at"] or 0),
            "generation": target,
            "profileDigest": self.profile_digest(project_path),
            "fts": self.fts_available,
            "numpy": _np is not None,
        }

    def search(self, project_path: str, vector: Sequence[float], model: str,
               limit: int = 8, generation: Optional[int] = None) -> List[Dict[str, object]]:
        if not vector:
            return []
        target = self.active_generation(project_path) if generation is None else generation
        matrix, rows = self._load(project_path, model, target)
        if not rows:
            return []
        query = normalize(vector)
        if _np is not None:
            scores = matrix @ _np.asarray(query, dtype="float32")
            order = scores.argsort()[::-1][:limit]
            hits = [(int(i), float(scores[i])) for i in order]
        else:
            scored = [(index, _dot(matrix[index], query)) for index in range(len(rows))]
            scored.sort(key=lambda item: item[1], reverse=True)
            hits = scored[:limit]
        results = []
        for index, score in hits:
            row = rows[index]
            results.append({
                "path": row["path"],
                "symbol": row["symbol"],
                "start_line": row["start_line"],
                "end_line": row["end_line"],
                "lang": row["lang"],
                "score": round(float(score), 4),
                "text": row["text"],
                "fileHash": row["file_hash"],
                "contentHash": row["content_hash"],
                "generation": target,
            })
        return results

    def lexical(self, project_path: str, query: str, limit: int = 100,
                generation: Optional[int] = None) -> Tuple[List[Dict[str, object]], str]:
        """Lexical candidates plus a source label: ``fts5`` or ``literal``."""
        text = (query or "").strip()
        if not text:
            return [], "empty"
        target = self.active_generation(project_path) if generation is None else generation
        with self._connect() as connection:
            if self.fts_available:
                try:
                    rows = connection.execute(
                        "SELECT c.path, c.symbol, c.start_line, c.end_line, c.lang, c.text, "
                        "c.file_hash, c.content_hash, c.generation, "
                        "bm25(code_fts) AS rank "
                        "FROM code_fts JOIN code_chunks c ON c.path = code_fts.path "
                        "AND c.content_hash = substr(code_fts.chunk_id, instr(code_fts.chunk_id, '|') + 1) "
                        "WHERE code_fts.project_path=? AND c.generation=? "
                        "AND code_fts.generation=? AND code_fts MATCH ? "
                        "ORDER BY rank LIMIT ?",
                        (project_path, target, str(target), _fts_query(text), limit)).fetchall()
                except sqlite3.Error:
                    rows = []
                if rows:
                    return [_lexical_row(row, "fts5", index)
                            for index, row in enumerate(rows)], "fts5"
            # Bounded literal/identifier matching: slower, always available, and
            # labelled as degraded so the caller does not claim semantic recall.
            rows = connection.execute(
                "SELECT path, symbol, start_line, end_line, lang, text, file_hash, "
                "content_hash, generation FROM code_chunks "
                "WHERE project_path=? AND generation=? AND (text LIKE ? OR path LIKE ?) "
                "LIMIT ?",
                (project_path, target, "%" + text[:80] + "%", "%" + text[:80] + "%", limit)
            ).fetchall()
        return [_lexical_row(row, "literal", index) for index, row in enumerate(rows)], "literal"

    def chunk_by_hash(self, project_path: str, path: str, value: str,
                      generation: Optional[int] = None) -> Optional[Dict[str, object]]:
        target = self.active_generation(project_path) if generation is None else generation
        with self._connect() as connection:
            row = connection.execute(
                "SELECT path, symbol, start_line, end_line, lang, text, file_hash, "
                "content_hash, generation FROM code_chunks "
                "WHERE project_path=? AND path=? AND content_hash=? AND generation=? LIMIT 1",
                (project_path, path, value, target)).fetchone()
        return dict(row) if row is not None else None

    def _load(self, project_path: str, model: str, generation: int):
        with self._connect() as connection:
            meta = connection.execute(
                "SELECT COUNT(*) AS chunks, IFNULL(MAX(id), 0) AS max_id "
                "FROM code_chunks WHERE project_path=? AND model=? AND generation=?",
                (project_path, model, generation)).fetchone()
            key = (project_path, model, int(meta["chunks"] or 0),
                   int(meta["max_id"] or 0), generation)
            if self._cache is not None and self._cache[0] == key:
                return self._cache[1], self._cache[2]
            rows = connection.execute(
                "SELECT path, lang, symbol, start_line, end_line, text, vector, dim, "
                "file_hash, content_hash FROM code_chunks "
                "WHERE project_path=? AND model=? AND generation=? ORDER BY id",
                (project_path, model, generation)).fetchall()
        records = [dict(row) for row in rows]
        if not records:
            self._cache = (key, None, [])
            return None, []
        dim = int(records[0]["dim"] or 0)
        usable = [record for record in records if int(record["dim"] or 0) == dim]
        if not usable:
            self._cache = (key, None, [])
            return None, []
        if _np is not None:
            matrix = _np.frombuffer(b"".join(record["vector"] for record in usable),
                                    dtype="float32").reshape(len(usable), dim)
        else:
            matrix = [unpack(record["vector"]) for record in usable]
        self._cache = (key, matrix, usable)
        return matrix, usable


def _lexical_row(row, source: str, index: int) -> Dict[str, object]:
    return {
        "path": row["path"],
        "symbol": row["symbol"],
        "start_line": row["start_line"],
        "end_line": row["end_line"],
        "lang": row["lang"],
        "text": row["text"],
        "fileHash": row["file_hash"],
        "contentHash": row["content_hash"],
        "generation": row["generation"],
        "score": 0.0,
        "source": source,
        "rank": index,
    }


def _fts_query(text: str) -> str:
    """Quote each token so FTS5 never parses user text as an operator."""
    tokens = [token for token in _split_tokens(text) if token]
    if not tokens:
        return '""'
    return " OR ".join('"%s"' % token.replace('"', '""') for token in tokens[:12])


def _split_tokens(text: str) -> List[str]:
    import re
    return re.findall(r"[A-Za-z_][A-Za-z0-9_]{1,}|[\u4e00-\u9fff]{2,}|\S{3,}", text)


def _dot(left: Sequence[float], right: Sequence[float]) -> float:
    return sum(a * b for a, b in zip(left, right))
