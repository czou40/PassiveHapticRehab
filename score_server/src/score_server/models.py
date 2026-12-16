from __future__ import annotations

import json
import re
import time
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from . import SUPPORTED_API_VERSION
from .db import MAX_FILES_PER_UPLOAD, MAX_TOTAL_UPLOAD_BYTES, MAX_FILE_BYTES

# ---------------------------------------------------------------------------
# Per-game payload models. Field names mirror the Android Room entities
# (SCORE-DB §6.3: per-game JSON field names are a cross-language contract).
# The server recomputes score/maximizing/minimizing from the raw metrics so
# the stored numbers always match the app's definitions.
# ---------------------------------------------------------------------------


class _Payload(BaseModel):
    # The payload mirrors the full mobile table row; fields we don't validate
    # (device-local `id`, envelope duplication, future columns) are tolerated
    # and preserved verbatim in the stored `payload` JSON.
    model_config = ConfigDict(populate_by_name=True, extra="ignore")

    start_time: int = Field(gt=0, alias="startTime")
    end_time: int = Field(gt=0, alias="endTime")

    @model_validator(mode="after")
    def _check_window(self) -> "_Payload":
        if self.end_time <= self.start_time:
            raise ValueError("endTime must be after startTime")
        return self


class Game1Payload(_Payload):
    min_angles: list[float] = Field(min_length=1, alias="minAngles")
    max_angles: list[float] = Field(min_length=1, alias="maxAngles")

    @model_validator(mode="after")
    def _check_rounds(self) -> "Game1Payload":
        if len(self.min_angles) != len(self.max_angles):
            raise ValueError("minAngles and maxAngles must have the same length")
        return self

    @property
    def num_rounds(self) -> int:
        return len(self.min_angles)

    @property
    def avg_min(self) -> float:
        return sum(self.min_angles) / len(self.min_angles)

    @property
    def avg_max(self) -> float:
        return sum(self.max_angles) / len(self.max_angles)

    @property
    def score(self) -> float:
        return self.avg_max - self.avg_min

    @property
    def maximizing_score(self) -> float:
        return self.avg_max

    @property
    def minimizing_score(self) -> float:
        return self.avg_min


class Game5Payload(_Payload):
    tap_counts: list[float] = Field(min_length=1, alias="tapCounts")

    @property
    def num_rounds(self) -> int:
        return len(self.tap_counts)

    @property
    def avg_taps(self) -> float:
        return sum(self.tap_counts) / len(self.tap_counts)

    @property
    def score(self) -> float:
        return self.avg_taps

    @property
    def maximizing_score(self) -> float:
        return self.avg_taps

    @property
    def minimizing_score(self) -> float:
        return 0.0


# Dispatcher mirroring the Android GameResultMapper registry (SCORE-DB §4.3):
# Unity `Game` enum name -> (table, payload model). Add new games here.
GAMES: dict[str, tuple[str, type]] = {
    "Game1": ("game1_results", Game1Payload),
    "Game5": ("game5_results", Game5Payload),
}

# Game5 per-finger mapping: `tapCounts[i]` is the tap count of the i-th
# finger round. The round order is Unity Game5Workflow's stage sequence
# (INDEX -> MIDDLE -> RING -> PINKIE), mirrored by Android's
# Game5ProgressActivity. Fingers with no round in a session simply have no
# value at that index (tapCounts may be shorter than this list).
FINGER_NAMES: tuple[str, ...] = ("index", "middle", "ring", "pinkie")

# The game-specific metric columns stored as JSON, per table.
_METRIC_COLUMNS = {
    "game1_results": ("min_angles", "max_angles"),
    "game5_results": ("tap_counts",),
}


# ---------------------------------------------------------------------------
# Media (recorded video) upload. Transport: chunked resumable uploads so a
# flaky clinic Wi-Fi never loses a multi-hundred-MB recording. Wire shape:
#   POST /v1/uploads/init        UploadInitIn  -> {uploadId, chunkSize, resumed}
#   PUT  /v1/uploads/{u}/files/{i}/chunks/{n}   raw bytes (idempotent re-PUT)
#   POST /v1/uploads/{u}/finalize              -> {session}
# `sessionId` (device-minted UUID) is the idempotency/resume key, exactly
# like the score tables.
# ---------------------------------------------------------------------------

_SAFE_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")


class MediaFileIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    name: str = Field(min_length=1, max_length=200)
    size_bytes: int = Field(ge=0, alias="sizeBytes")
    sha256: str = Field(min_length=64, max_length=64)
    content_type: str = Field(min_length=3, max_length=127, alias="contentType")


class UploadInitIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    api_version: int = Field(alias="apiVersion")
    patient_id: str = Field(min_length=1, alias="patientId")
    session_id: str = Field(min_length=1, max_length=64, alias="sessionId")
    test_type: str = Field(min_length=1, max_length=64, alias="testType")
    device_model: str | None = Field(default=None, alias="deviceModel")
    app_version: str | None = Field(default=None, alias="appVersion")
    metadata: dict[str, Any] = Field(default_factory=dict)
    files: list[MediaFileIn] = Field(min_length=1, max_length=MAX_FILES_PER_UPLOAD)

    @model_validator(mode="after")
    def _check_files(self) -> "UploadInitIn":
        for i, f in enumerate(self.files):
            # Names are joined straight onto the media path on finalize.
            if not _SAFE_NAME.fullmatch(f.name):
                raise ValueError(
                    f"file {i}: name must match [A-Za-z0-9][A-Za-z0-9._-]* "
                    "(no spaces, separators, or leading dots)"
                )
            if len(f.sha256) != 64 or any(c not in "0123456789abcdef" for c in f.sha256):
                raise ValueError(f"file {i}: sha256 must be 64 lowercase hex chars")
        if sum(f.size_bytes for f in self.files) > MAX_TOTAL_UPLOAD_BYTES:
            raise ValueError(
                f"total upload size exceeds {MAX_TOTAL_UPLOAD_BYTES} bytes"
            )
        if any(f.size_bytes > MAX_FILE_BYTES for f in self.files):
            raise ValueError(f"a single file exceeds {MAX_FILE_BYTES} bytes")
        return self


class ScoreRecordIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    game: str
    session_id: str = Field(min_length=1, alias="sessionId")
    payload: dict[str, Any]


class ScoreBatchIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    api_version: int = Field(alias="apiVersion")
    patient_id: str = Field(min_length=1, alias="patientId")
    device_model: str | None = Field(default=None, alias="deviceModel")
    app_version: str | None = Field(default=None, alias="appVersion")
    records: list[ScoreRecordIn] = Field(min_length=1, max_length=500)


class RecordValidationError(Exception):
    """A record failed game-specific validation; message is client-safe."""


def parse_batch(batch: ScoreBatchIn) -> list[tuple[str, dict]]:
    """Validate the whole batch (atomic: one bad record rejects the batch)
    and return (table, row) pairs, ready for Database.upsert_score."""
    if batch.api_version != SUPPORTED_API_VERSION:
        raise RecordValidationError(
            f"unsupported apiVersion {batch.api_version} "
            f"(server supports {SUPPORTED_API_VERSION})"
        )
    rows: list[tuple[str, dict]] = []
    for i, record in enumerate(batch.records):
        game = record.game
        if game not in GAMES:
            raise RecordValidationError(
                f"record {i}: unknown game {game!r} (mapped games: {sorted(GAMES)})"
            )
        table, model = GAMES[game]
        try:
            payload = model.model_validate(record.payload)
        except ValidationError as e:
            first = e.errors()[0]
            loc = ".".join(str(p) for p in first["loc"] if p != "payload")
            raise RecordValidationError(
                f"record {i} ({game}): invalid {loc or 'payload'}: {first['msg']}"
            ) from e

        metric_json = {
            col: json.dumps(getattr(payload, col)) for col in _METRIC_COLUMNS[table]
        }
        row: dict = {
                "patient_id": batch.patient_id,
                "session_id": record.session_id,
                "start_time": payload.start_time,
                "end_time": payload.end_time,
                "score": payload.score,
                "max_score": payload.maximizing_score,
                "min_score": payload.minimizing_score,
                **metric_json,
                "num_rounds": payload.num_rounds,
                "payload": json.dumps(record.payload),
                "received_at": _now_ms(),
        }
        rows.append((table, row))
    return rows


def _now_ms() -> int:
    return int(time.time() * 1000)
