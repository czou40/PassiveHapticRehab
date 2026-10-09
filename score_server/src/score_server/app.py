from __future__ import annotations

from http import HTTPStatus

from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import JSONResponse

from . import SUPPORTED_API_VERSION, __version__
from .config import Config
from .db import Database
from .models import RecordValidationError, ScoreBatchIn, parse_batch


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
