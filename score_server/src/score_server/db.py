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
"""

_TOKEN_PREFIX = "phr_"

# Tables holding one row per finished session. The read API only ever
# touches these; the table name is whitelisted here (never interpolated
# from a query parameter directly).
_SCORE_TABLES = frozenset({"game1_results", "game5_results"})


def _now_ms() -> int:
    return int(time.time() * 1000)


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
