from __future__ import annotations

import json
from contextlib import closing
from http import HTTPStatus
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException, Query
from fastapi.responses import HTMLResponse, JSONResponse

from . import SUPPORTED_API_VERSION, __version__
from .config import Config
from .db import Database
from .models import FINGER_NAMES, GAMES, RecordValidationError, ScoreBatchIn, parse_batch

# Self-contained web UI (no CDN assets): one HTML file next to the package.
_INDEX_HTML = Path(__file__).parent / "static" / "index.html"


def create_app(config: Config) -> FastAPI:
    db = Database(config.db_path)
    db.init()

    app = FastAPI(
        title="PHL Score Server",
        version=__version__,
        description="Score sync server for the Passive Haptic Rehab app (SCORE-DB §6).",
    )

    @app.get("/healthz")
    def healthz() -> dict:
        return {"status": "ok", "version": __version__, "apiVersion": SUPPORTED_API_VERSION}

    @app.get("/", include_in_schema=False)
    def index() -> HTMLResponse:
        """The web UI. The page itself carries no patient data — all data
        comes from the authenticated read endpoints below."""
        try:
            html = _INDEX_HTML.read_text(encoding="utf-8")
        except OSError:
            raise HTTPException(
                status_code=HTTPStatus.INTERNAL_SERVER_ERROR,
                detail="web UI assets missing from this installation",
            )
        return HTMLResponse(html)

    @app.get("/v1/patients")
    def list_patients(authorization: str | None = Header(default=None)):
        """Patients with at least a name/UUID — for the web UI's patient
        picker. Authenticated with a read token, not a patient token."""
        _authenticate_read(db, authorization)
        with closing(db.connect()) as conn:
            rows = conn.execute(
                "SELECT patient_id, name, created_at, last_seen_at FROM patients "
                "ORDER BY name COLLATE NOCASE, created_at"
            ).fetchall()
        return {"patients": [dict(r) for r in rows]}

    @app.get("/v1/patients/{patient_id}/sessions")
    def get_patient_sessions(
        patient_id: str,
        game: str = "Game5",
        from_: int | None = Query(default=None, alias="from", description="inclusive start_time lower bound, epoch ms"),
        to: int | None = Query(default=None, description="inclusive start_time upper bound, epoch ms"),
        authorization: str | None = Header(default=None),
    ):
        """Finished sessions for one patient + game, oldest first.
        Game5 sessions carry a `per_finger` list (taps, FINGER_NAMES order);
        Game1 sessions carry `min_angles`/`max_angles` (per round)."""
        _authenticate_read(db, authorization)
        if db.get_patient(patient_id) is None:
            raise HTTPException(
                status_code=HTTPStatus.NOT_FOUND, detail="unknown patientId"
            )
        entry = GAMES.get(game)
        if entry is None:
            raise HTTPException(
                status_code=HTTPStatus.NOT_FOUND,
                detail=f"unknown game {game!r} (mapped games: {sorted(GAMES)})",
            )
        table, _model = entry
        rows = db.get_sessions(table, patient_id, from_ms=from_, to_ms=to)
        return {
            "patient_id": patient_id,
            "game": game,
            "fingers": list(FINGER_NAMES) if table == "game5_results" else None,
            "count": len(rows),
            "sessions": [_session_detail(table, r) for r in rows],
        }

    @app.post("/v1/scores")
    def post_scores(
        batch: ScoreBatchIn,
        authorization: str | None = Header(default=None),
    ):
        patient = _authenticate(db, authorization)
        if batch.patient_id != patient["patient_id"]:
            raise HTTPException(
                status_code=HTTPStatus.FORBIDDEN,
                detail="patientId does not match the credentials",
            )
        try:
            rows = parse_batch(batch)
        except RecordValidationError as e:
            return JSONResponse(
                status_code=HTTPStatus.BAD_REQUEST, content={"error": str(e)}
            )

        accepted = sum(db.upsert_score(table, row) for table, row in rows)
        db.touch(batch.patient_id, batch.device_model, batch.app_version)
        return {
            "accepted": accepted,
            "skipped": len(rows) - accepted,
            "records": len(rows),
        }

    return app


def _session_detail(table: str, row) -> dict:
    """Flatten a stored session row for the read API. The metric columns are
    JSON text (see models._METRIC_COLUMNS); per_finger is the positional
    Game5 tap list, paired with FINGER_NAMES by index."""
    detail: dict = {
        "session_id": row["session_id"],
        "start_time": row["start_time"],
        "end_time": row["end_time"],
        "score": row["score"],
        "max_score": row["max_score"],
        "min_score": row["min_score"],
        "num_rounds": row["num_rounds"],
    }
    if table == "game5_results":
        detail["per_finger"] = json.loads(row["tap_counts"])
    else:
        detail["min_angles"] = json.loads(row["min_angles"])
        detail["max_angles"] = json.loads(row["max_angles"])
    return detail


def _authenticate(db: Database, authorization: str | None) -> dict:
    if not authorization or not authorization.lower().startswith("bearer "):
        raise HTTPException(status_code=HTTPStatus.UNAUTHORIZED, detail="missing bearer token")
    token = authorization[7:].strip()
    patient = db.authenticate(token)
    if patient is None:
        raise HTTPException(status_code=HTTPStatus.UNAUTHORIZED, detail="invalid token")
    if patient["disabled"]:
        raise HTTPException(
            status_code=HTTPStatus.FORBIDDEN, detail="patient account is disabled"
        )
    return dict(patient)


def _authenticate_read(db: Database, authorization: str | None) -> None:
    """Read-token auth for the web UI endpoints. Distinct from patient
    tokens: a read token grants no write access and is minted with
    `score-server create-read-token`."""
    if not authorization or not authorization.lower().startswith("bearer "):
        raise HTTPException(status_code=HTTPStatus.UNAUTHORIZED, detail="missing read token")
    row = db.authenticate_read_token(authorization[7:].strip())
    if row is None:
        raise HTTPException(
            status_code=HTTPStatus.UNAUTHORIZED, detail="invalid read token"
        )
    if row["disabled"]:
        raise HTTPException(status_code=HTTPStatus.FORBIDDEN, detail="read token is disabled")
