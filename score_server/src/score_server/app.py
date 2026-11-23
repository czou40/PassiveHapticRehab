from __future__ import annotations

import hashlib
import json
import shutil
from contextlib import closing
from http import HTTPStatus
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse

from . import SUPPORTED_API_VERSION, __version__
from .config import Config
from .db import (
    CHUNK_SIZE,
    MAX_CHUNK_HEADER_BYTES,
    Database,
    media_session_dir,
)
from .models import (
    FINGER_NAMES,
    GAMES,
    RecordValidationError,
    ScoreBatchIn,
    UploadInitIn,
    parse_batch,
)

# Self-contained web UI (no CDN assets): one HTML file next to the package.
_INDEX_HTML = Path(__file__).parent / "static" / "index.html"


def create_app(config: Config) -> FastAPI:
    db = Database(config.db_path)
    db.init()
    media_root = config.media_root
    media_root.mkdir(parents=True, exist_ok=True)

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

    # ------------------------------------------------------------------
    # Media (recorded video) uploads — chunked + resumable
    # ------------------------------------------------------------------

    @app.post("/v1/uploads/init")
    def init_upload(
        body: UploadInitIn,
        authorization: str | None = Header(default=None),
    ):
        """Open (or resume) an upload. Re-init with the same (patient,
        session) returns the same uploadId — that is the resume path after
        a dropped connection. An already-finalized session comes back with
        `finalized: true` so the device can mark it synced."""
        patient = _authenticate(db, authorization)
        if body.patient_id != patient["patient_id"]:
            raise HTTPException(
                status_code=HTTPStatus.FORBIDDEN,
                detail="patientId does not match the credentials",
            )
        if body.api_version != SUPPORTED_API_VERSION:
            return JSONResponse(
                status_code=HTTPStatus.BAD_REQUEST,
                content={
                    "error": f"unsupported apiVersion {body.api_version} "
                    f"(server supports {SUPPORTED_API_VERSION})"
                },
            )
        files = [
            {
                "name": f.name,
                "size_bytes": f.size_bytes,
                "sha256": f.sha256,
                "content_type": f.content_type,
            }
            for f in body.files
        ]
        upload_id, state = db.media_init(
            patient_id=patient["patient_id"],
            session_id=body.session_id,
            test_type=body.test_type,
            metadata_json=json.dumps(body.metadata),
            files=files,
            device_model=body.device_model,
            app_version=body.app_version,
        )
        return {
            "uploadId": upload_id,
            "chunkSize": CHUNK_SIZE,
            "resumed": state == "open",
            "finalized": state == "finalized",
        }

    @app.put("/v1/uploads/{upload_id}/files/{file_idx}/chunks/{chunk_idx}")
    async def upload_chunk(
        upload_id: str,
        file_idx: int,
        chunk_idx: int,
        request: Request,
        authorization: str | None = Header(default=None),
    ):
        """Store one chunk (idempotent: re-PUT overwrites the same slice).
        Chunk i is the fixed slice [i*chunkSize, min(size, (i+1)*chunkSize)),
        so the whole file is exactly partitioned and "bytes received ==
        file size" implies every byte is present."""
        patient = _authenticate(db, authorization)
        up = db.media_get(upload_id)
        if up is None or up["patient_id"] != patient["patient_id"]:
            raise HTTPException(status_code=HTTPStatus.NOT_FOUND, detail="unknown upload")
        if up["status"] != "open":
            return JSONResponse(
                status_code=HTTPStatus.CONFLICT, content={"error": "upload already finalized"}
            )
        file_row = next(
            (f for f in db.media_files(upload_id) if f["file_idx"] == file_idx), None
        )
        if file_row is None:
            raise HTTPException(
                status_code=HTTPStatus.NOT_FOUND, detail=f"unknown file index {file_idx}"
            )
        data = await request.body()
        if len(data) > MAX_CHUNK_HEADER_BYTES:
            return JSONResponse(
                status_code=HTTPStatus.REQUEST_ENTITY_TOO_LARGE,
                content={"error": f"chunk exceeds {MAX_CHUNK_HEADER_BYTES} bytes"},
            )
        size = file_row["size_bytes"]
        offset = chunk_idx * up["chunk_size"]
        if offset >= size:
            return JSONResponse(
                status_code=HTTPStatus.BAD_REQUEST,
                content={"error": f"chunk {chunk_idx} is past the end of a {size}-byte file"},
            )
        if len(data) > size - offset:
            return JSONResponse(
                status_code=HTTPStatus.BAD_REQUEST,
                content={"error": f"chunk {chunk_idx} exceeds the remaining file bytes"},
            )
        session_dir = media_session_dir(media_root, up["patient_id"], up["session_id"])
        part_dir = session_dir / ".partial" / str(file_idx)
        part_dir.mkdir(parents=True, exist_ok=True)
        (part_dir / f"{chunk_idx:08d}.part").write_bytes(data)
        db.record_chunk(upload_id, file_idx, chunk_idx, len(data))
        got, want = db.media_received(upload_id, file_idx)
        return {"received": got, "expected": want}

    @app.post("/v1/uploads/{upload_id}/finalize")
    def finalize_upload(
        upload_id: str,
        authorization: str | None = Header(default=None),
    ):
        """Verify (size + sha256 per file), move files into place, and store
        the session row. Idempotent: finalizing twice is a no-op."""
        patient = _authenticate(db, authorization)
        up = db.media_get(upload_id)
        if up is None or up["patient_id"] != patient["patient_id"]:
            raise HTTPException(status_code=HTTPStatus.NOT_FOUND, detail="unknown upload")
        if up["status"] != "open":
            row = db.media_finalize(upload_id)
            return {"session": _media_session_body(db, up, row)}

        session_dir = media_session_dir(media_root, up["patient_id"], up["session_id"])
        session_dir.mkdir(parents=True, exist_ok=True)
        part_root = session_dir / ".partial"
        for f in db.media_files(upload_id):
            idx = f["file_idx"]
            chunk_dir = part_root / str(idx)
            chunk_files = sorted(chunk_dir.glob("*.part")) if chunk_dir.exists() else []
            got = sum(p.stat().st_size for p in chunk_files)
            want = f["size_bytes"]
            if got != want:
                return JSONResponse(
                    status_code=HTTPStatus.UNPROCESSABLE_ENTITY,
                    content={
                        "error": f"file {idx} ({f['name']}) incomplete: {got}/{want} bytes received; "
                        "resume by re-PUTting the missing chunks"
                    },
                )
            digest = hashlib.sha256()
            tmp = session_dir / f"{f['name']}.tmp"
            try:
                with open(tmp, "wb") as out:
                    for p in chunk_files:
                        with open(p, "rb") as inp:
                            while True:
                                block = inp.read(1024 * 1024)
                                if not block:
                                    break
                                digest.update(block)
                                out.write(block)
            except OSError as e:
                tmp.unlink(missing_ok=True)
                raise HTTPException(
                    status_code=HTTPStatus.INTERNAL_SERVER_ERROR, detail=f"assembly failed: {e}"
                ) from e
            if digest.hexdigest() != f["sha256"]:
                tmp.unlink(missing_ok=True)
                return JSONResponse(
                    status_code=HTTPStatus.UNPROCESSABLE_ENTITY,
                    content={"error": f"file {idx} ({f['name']}) sha256 mismatch; re-upload the file"},
                )
            tmp.replace(session_dir / f["name"])
            shutil.rmtree(chunk_dir, ignore_errors=True)
        shutil.rmtree(part_root, ignore_errors=True)
        row = db.media_finalize(upload_id)
        db.touch(patient["patient_id"], up["device_model"], up["app_version"])
        return {"session": _media_session_body(db, up, row)}

    @app.get("/v1/patients/{patient_id}/media")
    def list_media(
        patient_id: str,
        authorization: str | None = Header(default=None),
        token: str | None = Query(default=None),
    ):
        """Recorded sessions for one patient (web UI / clinician access)."""
        _authenticate_read(db, authorization, token)
        if db.get_patient(patient_id) is None:
            raise HTTPException(status_code=HTTPStatus.NOT_FOUND, detail="unknown patientId")
        rows = db.list_media_sessions(patient_id)
        sessions = []
        for r in rows:
            sessions.append(
                {
                    "session_id": r["session_id"],
                    "test_type": r["test_type"],
                    "metadata": json.loads(r["metadata"]),
                    "device_model": r["device_model"],
                    "app_version": r["app_version"],
                    "received_at": r["received_at"],
                    "files": json.loads(r["files"]),
                }
            )
        return {"patient_id": patient_id, "count": len(sessions), "sessions": sessions}

    @app.get("/v1/patients/{patient_id}/media/{session_id}/files/{file_idx}")
    def download_media_file(
        patient_id: str,
        session_id: str,
        file_idx: int,
        request: Request,
        authorization: str | None = Header(default=None),
        token: str | None = Query(default=None),
    ):
        """Stream one recorded file. Starlette's FileResponse answers
        `Range` requests with 206, which is what the browser <video> tag
        probes for. Auth is via the read token — header for fetch(), or the
        `token` query param, which <video> tags cannot put in headers."""
        _authenticate_read(db, authorization, token)
        if db.get_patient(patient_id) is None:
            raise HTTPException(status_code=HTTPStatus.NOT_FOUND, detail="unknown patientId")
        file_row = next(
            (f for f in db.media_session_files(patient_id, session_id) if f["file_idx"] == file_idx),
            None,
        )
        if file_row is None:
            raise HTTPException(status_code=HTTPStatus.NOT_FOUND, detail="unknown media session or file")
        try:
            path = media_session_dir(media_root, patient_id, session_id) / file_row["name"]
        except ValueError:
            raise HTTPException(status_code=HTTPStatus.NOT_FOUND, detail="invalid path") from None
        if not path.is_file():
            raise HTTPException(
                status_code=HTTPStatus.NOT_FOUND, detail="file missing from storage"
            )
        return FileResponse(
            path, media_type=file_row["content_type"], filename=file_row["name"]
        )

    return app


def _media_session_body(db: Database, up: object, row) -> dict:
    files = db.media_session_files(up["patient_id"], up["session_id"])  # type: ignore[index]
    return {
        "session_id": row["session_id"],
        "test_type": row["test_type"],
        "metadata": json.loads(row["metadata"]),
        "received_at": row["received_at"],
        "files": [dict(f) for f in files],
    }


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


def _authenticate_read(
    db: Database, authorization: str | None, token_query: str | None = None
) -> None:
    """Read-token auth for the web UI endpoints. Distinct from patient
    tokens: a read token grants no write access and is minted with
    `score-server create-read-token`. `token_query` is accepted because
    <video> tags cannot send headers (the download endpoint)."""
    token: str | None = None
    if authorization and authorization.lower().startswith("bearer "):
        token = authorization[7:].strip()
    elif token_query:
        token = token_query
    if not token:
        raise HTTPException(status_code=HTTPStatus.UNAUTHORIZED, detail="missing read token")
    row = db.authenticate_read_token(token)
    if row is None:
        raise HTTPException(
            status_code=HTTPStatus.UNAUTHORIZED, detail="invalid read token"
        )
    if row["disabled"]:
        raise HTTPException(status_code=HTTPStatus.FORBIDDEN, detail="read token is disabled")
