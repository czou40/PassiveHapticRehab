from __future__ import annotations

import hashlib
import secrets
import sqlite3
import time
import uuid
from contextlib import closing
from pathlib import Path

SCHEMA = """
CREATE TABLE IF NOT EXISTS patients (
    patient_id   TEXT PRIMARY KEY,
    name         TEXT NOT NULL DEFAULT '',
    token_hash   TEXT NOT NULL UNIQUE,   -- sha256 hex of the bearer token
    device_model TEXT,
    app_version  TEXT,
    created_at   INTEGER NOT NULL,       -- epoch millis, UTC
    last_seen_at INTEGER,
    disabled     INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS game1_results (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    patient_id   TEXT NOT NULL,
    session_id   TEXT NOT NULL,          -- UUID, minted on the device
    start_time   INTEGER NOT NULL,       -- epoch millis, UTC
    end_time     INTEGER NOT NULL,
    score        REAL NOT NULL,
    max_score    REAL NOT NULL,          -- maximizingScore
    min_score    REAL NOT NULL,          -- minimizingScore
    min_angles   TEXT NOT NULL,          -- JSON list[float]
    max_angles   TEXT NOT NULL,          -- JSON list[float]
    num_rounds   INTEGER NOT NULL,
    payload      TEXT NOT NULL,          -- verbatim JSON row as received
    received_at  INTEGER NOT NULL,
    UNIQUE (patient_id, session_id)
);

CREATE TABLE IF NOT EXISTS read_tokens (
    id         INTEGER PRIMARY KEY,
    name       TEXT NOT NULL DEFAULT '',
    token_hash TEXT NOT NULL UNIQUE,   -- sha256 hex of the bearer token
    created_at INTEGER NOT NULL,       -- epoch millis, UTC
    disabled   INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS game5_results (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    patient_id   TEXT NOT NULL,
    session_id   TEXT NOT NULL,
    start_time   INTEGER NOT NULL,
    end_time     INTEGER NOT NULL,
    score        REAL NOT NULL,
    max_score    REAL NOT NULL,
    min_score    REAL NOT NULL,
    tap_counts   TEXT NOT NULL,          -- JSON list[float]
    num_rounds   INTEGER NOT NULL,
    payload      TEXT NOT NULL,
    received_at  INTEGER NOT NULL,
    UNIQUE (patient_id, session_id)
);

CREATE TABLE IF NOT EXISTS media_sessions (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    patient_id    TEXT NOT NULL,
    session_id    TEXT NOT NULL,          -- UUID, minted on the device
    test_type     TEXT NOT NULL,          -- e.g. 'EyeTracking', 'ReadingTest'
    metadata      TEXT NOT NULL,          -- device-supplied JSON, verbatim
    device_model  TEXT,
    app_version   TEXT,
    received_at   INTEGER NOT NULL,
    UNIQUE (patient_id, session_id)
);

CREATE TABLE IF NOT EXISTS media_uploads (
    upload_id     TEXT PRIMARY KEY,       -- server-minted UUID
    patient_id    TEXT NOT NULL,
    session_id    TEXT NOT NULL,          -- device UUID; resume key
    test_type     TEXT NOT NULL,
    metadata      TEXT NOT NULL DEFAULT '{}',
    device_model  TEXT,
    app_version   TEXT,
    chunk_size    INTEGER NOT NULL,       -- canonical chunk size for this upload
    status        TEXT NOT NULL DEFAULT 'open',  -- 'open' | 'finalized'
    created_at    INTEGER NOT NULL,
    finalized_at  INTEGER,
    UNIQUE (patient_id, session_id)
);

CREATE TABLE IF NOT EXISTS media_files (
    id             INTEGER PRIMARY KEY,
    upload_id      TEXT NOT NULL,
    file_idx       INTEGER NOT NULL,      -- positional index from init
    name           TEXT NOT NULL,         -- validated: no separators, no leading dots
    size_bytes     INTEGER NOT NULL,
    sha256         TEXT NOT NULL,         -- lowercase hex, verified at finalize
    content_type   TEXT NOT NULL,
    UNIQUE (upload_id, file_idx)
);

CREATE TABLE IF NOT EXISTS media_chunks (
    upload_id  TEXT NOT NULL,
    file_idx   INTEGER NOT NULL,
    chunk_idx  INTEGER NOT NULL,
    byte_count INTEGER NOT NULL,
    PRIMARY KEY (upload_id, file_idx, chunk_idx)
);
"""

_TOKEN_PREFIX = "phr_"

# Tables holding one row per finished session. The read API only ever
# touches these; the table name is whitelisted here (never interpolated
# from a query parameter directly).
_SCORE_TABLES = frozenset({"game1_results", "game5_results"})

# Upload limits (app.py enforces them; the media path layout assumes them).
# 8 MiB chunks keep every HTTP request small enough for any proxy buffer.
CHUNK_SIZE = 8 * 1024 * 1024
MAX_FILE_BYTES = 512 * 1024 * 1024
MAX_TOTAL_UPLOAD_BYTES = 1024 * 1024 * 1024
MAX_FILES_PER_UPLOAD = 4
MAX_CHUNK_HEADER_BYTES = 16 * 1024 * 1024


def _now_ms() -> int:
    return int(time.time() * 1000)


def media_session_dir(media_root: Path, patient_id: str, session_id: str) -> Path:
    """On-disk location for a session's files: <media_root>/<patient>/<session>.
    Both ids come from validated DB rows, so path traversal is not reachable,
    but reject separators outright as a second layer."""
    for part in (patient_id, session_id):
        if "/" in part or "\\" in part or part in ("", ".", ".."):
            raise ValueError(f"unsafe media path component {part!r}")
    return media_root / patient_id / session_id


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def mint_token() -> str:
    return _TOKEN_PREFIX + secrets.token_urlsafe(32)


class Database:
    def __init__(self, path: str | Path) -> None:
        self.path = Path(path)

    def connect(self) -> sqlite3.Connection:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        conn = sqlite3.connect(self.path)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA busy_timeout=5000")
        conn.execute("PRAGMA foreign_keys=ON")
        return conn

    def init(self) -> None:
        with closing(self.connect()) as conn:
            conn.executescript(SCHEMA)

    # ---- patients -------------------------------------------------------

    def create_patient(self, name: str = "") -> tuple[str, str]:
        """Create a patient + bearer token. The token is returned once only;
        only its sha256 hash is stored."""
        patient_id = str(uuid.uuid4())
        token = mint_token()
        with closing(self.connect()) as conn:
            conn.execute(
                "INSERT INTO patients (patient_id, name, token_hash, created_at) "
                "VALUES (?, ?, ?, ?)",
                (patient_id, name, hash_token(token), _now_ms()),
            )
            conn.commit()
        return patient_id, token

    def get_patients(self) -> list[sqlite3.Row]:
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT * FROM patients ORDER BY created_at"
            ).fetchall()

    def authenticate(self, token: str) -> sqlite3.Row | None:
        """Look up a patient by bearer token. Returns None for unknown or
        disabled tokens (the endpoint maps both to an error)."""
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT * FROM patients WHERE token_hash = ?",
                (hash_token(token),),
            ).fetchone()

    # ---- read tokens (web UI) -------------------------------------------

    def create_read_token(self, name: str = "") -> str:
        """Create a token for the read-only web UI. Like patient tokens it is
        returned once only; only its sha256 hash is stored."""
        token = mint_token()
        with closing(self.connect()) as conn:
            conn.execute(
                "INSERT INTO read_tokens (name, token_hash, created_at) "
                "VALUES (?, ?, ?)",
                (name, hash_token(token), _now_ms()),
            )
            conn.commit()
        return token

    def get_read_tokens(self) -> list[sqlite3.Row]:
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT id, name, created_at, disabled FROM read_tokens "
                "ORDER BY created_at"
            ).fetchall()

    def authenticate_read_token(self, token: str) -> sqlite3.Row | None:
        """Look up a web UI token by hash. Returns None for unknown tokens."""
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT * FROM read_tokens WHERE token_hash = ?",
                (hash_token(token),),
            ).fetchone()

    def set_read_token_disabled(self, token_id: int, disabled: bool) -> bool:
        with closing(self.connect()) as conn:
            cur = conn.execute(
                "UPDATE read_tokens SET disabled = ? WHERE id = ?",
                (int(disabled), token_id),
            )
            conn.commit()
            return cur.rowcount > 0

    def get_patient(self, patient_id: str) -> sqlite3.Row | None:
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT * FROM patients WHERE patient_id = ?",
                (patient_id,),
            ).fetchone()

    def set_disabled(self, patient_id: str, disabled: bool) -> bool:
        with closing(self.connect()) as conn:
            cur = conn.execute(
                "UPDATE patients SET disabled = ? WHERE patient_id = ?",
                (int(disabled), patient_id),
            )
            conn.commit()
            return cur.rowcount > 0

    def touch(self, patient_id: str, device_model: str | None, app_version: str | None) -> None:
        with closing(self.connect()) as conn:
            conn.execute(
                "UPDATE patients SET last_seen_at = ?, device_model = COALESCE(?, device_model), "
                "app_version = COALESCE(?, app_version) WHERE patient_id = ?",
                (_now_ms(), device_model, app_version, patient_id),
            )
            conn.commit()

    # ---- scores ----------------------------------------------------------

    def get_sessions(
        self,
        table: str,
        patient_id: str,
        from_ms: int | None = None,
        to_ms: int | None = None,
    ) -> list[sqlite3.Row]:
        """Finished sessions for one patient, oldest first. Optional inclusive
        window on start_time (epoch millis)."""
        if table not in _SCORE_TABLES:
            raise ValueError(f"unknown score table {table!r}")
        where = ["patient_id = ?"]
        params: list = [patient_id]
        if from_ms is not None:
            where.append("start_time >= ?")
            params.append(from_ms)
        if to_ms is not None:
            where.append("start_time <= ?")
            params.append(to_ms)
        with closing(self.connect()) as conn:
            return conn.execute(
                f"SELECT * FROM {table} WHERE {' AND '.join(where)} "
                "ORDER BY start_time ASC, id ASC",
                params,
            ).fetchall()

    # ---- media uploads -----------------------------------------------------

    def media_init(
        self,
        patient_id: str,
        session_id: str,
        test_type: str,
        metadata_json: str,
        files: list[dict],
        device_model: str | None = None,
        app_version: str | None = None,
    ) -> tuple[str, str]:
        """Open (or resume) an upload for (patient_id, session_id).
        Returns (upload_id, state) with state in {'created', 'open',
        'finalized'}; 'open'/'finalized' mean the upload already existed.
        The (patient_id, session_id) unique constraint makes re-init the
        resume mechanism: the same upload id comes back."""
        with closing(self.connect()) as conn:
            row = conn.execute(
                "SELECT upload_id, status FROM media_uploads "
                "WHERE patient_id = ? AND session_id = ?",
                (patient_id, session_id),
            ).fetchone()
            if row is not None:
                return row["upload_id"], row["status"]
            upload_id = str(uuid.uuid4())
            conn.execute(
                "INSERT INTO media_uploads "
                "(upload_id, patient_id, session_id, test_type, metadata, "
                " device_model, app_version, chunk_size, status, created_at) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'open', ?)",
                (
                    upload_id, patient_id, session_id, test_type, metadata_json,
                    device_model, app_version, CHUNK_SIZE, _now_ms(),
                ),
            )
            conn.executemany(
                "INSERT INTO media_files "
                "(upload_id, file_idx, name, size_bytes, sha256, content_type) "
                "VALUES (?, ?, ?, ?, ?, ?)",
                [
                    (upload_id, i, f["name"], f["size_bytes"], f["sha256"], f["content_type"])
                    for i, f in enumerate(files)
                ],
            )
            conn.commit()
            return upload_id, "created"

    def media_get(self, upload_id: str) -> sqlite3.Row | None:
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT * FROM media_uploads WHERE upload_id = ?", (upload_id,)
            ).fetchone()

    def media_files(self, upload_id: str) -> list[sqlite3.Row]:
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT * FROM media_files WHERE upload_id = ? ORDER BY file_idx",
                (upload_id,),
            ).fetchall()

    def record_chunk(self, upload_id: str, file_idx: int, chunk_idx: int, byte_count: int) -> None:
        with closing(self.connect()) as conn:
            conn.execute(
                "INSERT INTO media_chunks (upload_id, file_idx, chunk_idx, byte_count) "
                "VALUES (?, ?, ?, ?) ON CONFLICT (upload_id, file_idx, chunk_idx) "
                "DO UPDATE SET byte_count = excluded.byte_count",
                (upload_id, file_idx, chunk_idx, byte_count),
            )
            conn.commit()

    def media_received(self, upload_id: str, file_idx: int) -> tuple[int, int]:
        """(bytes received, bytes expected) for one file of an upload."""
        with closing(self.connect()) as conn:
            row = conn.execute(
                "SELECT COALESCE(SUM(c.byte_count), 0) AS got, f.size_bytes AS want "
                "FROM media_files f LEFT JOIN media_chunks c ON c.upload_id = f.upload_id "
                "AND c.file_idx = f.file_idx WHERE f.upload_id = ? AND f.file_idx = ? "
                "GROUP BY f.id",
                (upload_id, file_idx),
            ).fetchone()
            return (row["got"], row["want"]) if row else (0, 0)

    def media_finalize(self, upload_id: str) -> sqlite3.Row:
        """Mark the upload finalized and store the finished session row.
        The file bytes themselves live on disk under the media root (moved
        into place by the caller); this persists the metadata + file list.
        Idempotent: finalizing twice is a no-op returning the existing row."""
        with closing(self.connect()) as conn:
            up = conn.execute(
                "SELECT * FROM media_uploads WHERE upload_id = ?", (upload_id,)
            ).fetchone()
            if up is None:
                raise ValueError(f"unknown upload {upload_id!r}")
            if up["status"] == "finalized":
                return conn.execute(
                    "SELECT * FROM media_sessions "
                    "WHERE patient_id = ? AND session_id = ?",
                    (up["patient_id"], up["session_id"]),
                ).fetchone()
            conn.execute(
                "INSERT INTO media_sessions "
                "(patient_id, session_id, test_type, metadata, device_model, app_version, "
                " received_at) VALUES (?, ?, ?, ?, ?, ?, ?) "
                "ON CONFLICT (patient_id, session_id) DO NOTHING",
                (
                    up["patient_id"], up["session_id"], up["test_type"], up["metadata"],
                    up["device_model"], up["app_version"], _now_ms(),
                ),
            )
            conn.execute(
                "UPDATE media_uploads SET status = 'finalized', finalized_at = ? "
                "WHERE upload_id = ?",
                (_now_ms(), upload_id),
            )
            conn.execute("DELETE FROM media_chunks WHERE upload_id = ?", (upload_id,))
            conn.commit()
            return conn.execute(
                "SELECT * FROM media_sessions "
                "WHERE patient_id = ? AND session_id = ?",
                (up["patient_id"], up["session_id"]),
            ).fetchone()

    def list_media_sessions(self, patient_id: str) -> list[sqlite3.Row]:
        """Media sessions for a patient, oldest first, each with its file
        manifest attached as a JSON string in the `files` key."""
        import json as _json

        with closing(self.connect()) as conn:
            rows = conn.execute(
                "SELECT * FROM media_sessions WHERE patient_id = ? "
                "ORDER BY received_at ASC, id ASC",
                (patient_id,),
            ).fetchall()
            out = []
            for r in rows:
                files = conn.execute(
                    "SELECT f.file_idx, f.name, f.size_bytes, f.content_type "
                    "FROM media_files f JOIN media_uploads u ON u.upload_id = f.upload_id "
                    "WHERE u.patient_id = ? AND u.session_id = ? ORDER BY f.file_idx",
                    (patient_id, r["session_id"]),
                ).fetchall()
                d = dict(r)
                d["files"] = _json.dumps([dict(f) for f in files])
                out.append(d)
            return out

    def media_session_files(self, patient_id: str, session_id: str) -> list[sqlite3.Row]:
        """File manifest for one session (empty if none)."""
        with closing(self.connect()) as conn:
            return conn.execute(
                "SELECT f.file_idx, f.name, f.size_bytes, f.content_type "
                "FROM media_files f JOIN media_uploads u ON u.upload_id = f.upload_id "
                "WHERE u.patient_id = ? AND u.session_id = ? ORDER BY f.file_idx",
                (patient_id, session_id),
            ).fetchall()

    def upsert_score(self, table: str, row: dict) -> bool:
        """Idempotent insert; True if a new row was stored, False if the
        (patient_id, session_id) already existed (retry no-op)."""
        columns = ", ".join(row.keys())
        placeholders = ", ".join("?" for _ in row)
        with closing(self.connect()) as conn:
            cur = conn.execute(
                f"INSERT INTO {table} ({columns}) VALUES ({placeholders}) "
                "ON CONFLICT (patient_id, session_id) DO NOTHING",
                list(row.values()),
            )
            conn.commit()
            return cur.rowcount > 0
