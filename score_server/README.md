# PHL Score Server (v0)

The planned Python backend from **SCORE-DB.md §6**: the destination for the
Android app's one-way score sync. Devices POST finished, immutable session
records; the server is the archive. A read-only **web UI** at `/` shows
per-patient score history over time (per-finger for Game 5), behind a
revocable read token.

- **Stack:** FastAPI + Pydantic + stdlib `sqlite3` (WAL mode). No ORM.
- **Managed with:** `uv` (this directory is its own project, separate venv).
- **Deploy shape:** single-deployment, single-writer. Local-only for now;
  self-hosted later (bind `--host 0.0.0.0` behind a TLS-terminating reverse
  proxy when it goes public). Built for very few concurrent users — no
  caching, pagination, or auth beyond bearer tokens.

## Quickstart

```sh
cd score_server
uv sync

# 1. Create a patient. The token is printed ONCE (only its sha256 is stored).
uv run score-server create-patient --name "Patient A"

# 2. Create a web UI read token (printed ONCE) — see below for the UI.
uv run score-server create-read-token --name "clinic laptop"

# 3. Run the server (default: 127.0.0.1:8731)
uv run score-server serve

# 4. Push a batch
curl -X POST http://127.0.0.1:8731/v1/scores \
  -H "Authorization: Bearer <token>" -H 'Content-Type: application/json' \
  -d '{
    "apiVersion": 1,
    "patientId": "<patientId>",
    "deviceModel": "Pixel 8",
    "appVersion": "0.1.0",
    "records": [
      { "game": "Game1",
        "sessionId": "11111111-2222-3333-4444-555555555555",
        "payload": { "minAngles": [10.0, 20.0], "maxAngles": [80.0, 90.0],
                     "startTime": 1700000000000, "endTime": 1700000120000 } },
      { "game": "Game5",
        "sessionId": "66666666-7777-8888-9999-aaaaaaaaaaaa",
        "payload": { "tapCounts": [12.0, 18.0],
                     "startTime": 1700000200000, "endTime": 1700000300000 } }
    ]
  }'
# -> {"accepted": 2, "skipped": 0, "records": 2}
```

## Web UI

`GET /` serves a self-contained score viewer (one HTML file, no CDN assets —
works on an offline clinic LAN):

1. Mint a read token: `uv run score-server create-read-token --name "laptop"`.
2. Open `http://<host>:<port>/` and paste the token. It is stored in the
   browser's `localStorage` only (never sent to the device, never written to
   the DB in cleartext — only its sha256 hash is stored, like patient tokens).
3. Pick a patient + time range. Game 5 renders one line per finger
   (index/middle/ring/pinkie — the round order in `Game5Workflow`) plus a
   white average line, with a session table below.

For LAN access run `serve --host 0.0.0.0`. Read tokens are distinct from
patient tokens: a read token grants no write access, and a patient token
grants no read access.

## CLI

| Command | Purpose |
|---|---|
| `score-server serve [--host H --port P]` | run the HTTP server (web UI at `/`) |
| `score-server create-patient [--name N]` | mint a `patientId` + bearer token (shown once) |
| `score-server list-patients` | show patients, status, last-seen device |
| `score-server disable-patient <id>` / `enable-patient <id>` | kill/reinstate a token |
| `score-server create-read-token [--name N]` | mint a web UI read token (shown once) |
| `score-server list-read-tokens` | show read tokens (id, label, status) |
| `score-server disable-read-token <id>` / `enable-read-token <id>` | kill/reinstate a read token |

All commands accept `--db <path>`; `score-server` also reads `SCORE_DB_PATH`.

## Configuration

| Setting | Default | Override |
|---|---|---|
| DB path | `score_server/data/scores.db` (repo dir, gitignored; resolved relative to the package, not CWD) | `SCORE_DB_PATH` env var or `--db` flag |
| Media root | `score_server/data/media` (gitignored; recorded videos, see below) | `SCORE_MEDIA_PATH` env var or `--media-root` flag |
| Bind host / port | `127.0.0.1` / `8731` | `serve --host --port` |

## Wire format & semantics

- `POST /v1/scores` — the device ingest endpoint (patient bearer token).
  `GET /healthz` is unauthenticated (for uptime checks).
- **Read API** (web UI read token, `Authorization: Bearer <read token>`):
  - `GET /v1/patients` — `[{patient_id, name, created_at, last_seen_at}]`
    for the patient picker.
  - `GET /v1/patients/{patient_id}/sessions?game=Game5[&from=<ms>&to=<ms>]`
    — finished sessions oldest first. Game5 rows carry `per_finger`
    (taps, positional — index `i` of the list pairs with
    `fingers[i] = index/middle/ring/pinkie`; sessions with fewer rounds are
    shorter, the UI gaps/dims them). Game1 rows carry `min_angles` /
    `max_angles` (per round, not per finger). `from`/`to` are inclusive
    `start_time` bounds in epoch ms.
  - `GET /v1/patients/{patient_id}/media` — finished recording sessions
    (newest first) with their files. The web UI's video players use
    `GET /v1/patients/{patient_id}/media/{session_id}/files/{file_idx}`
    (HTTP Range requests are supported for `<video>` seeking; the token can
    also be passed as `?token=` since `<video>` tags can't set headers).
- **Recorded-video uploads** (patient bearer token) — the eye-tracking and
  reading tests record an MP4 + a small face-presence CSV sidecar and upload
  them here. Files are too big for a single POST on clinic Wi-Fi, so the
  protocol is chunked and resumable:
  1. `POST /v1/uploads/init` — `{apiVersion, patientId, sessionId,
     testType, deviceModel?, appVersion?, metadata, files: [{name,
     sizeBytes, sha256, contentType}]}` → `{uploadId, chunkSize,
     resumed, finalized}`. Idempotent: re-init with the same
     `(patientId, sessionId)` returns the same `uploadId` (the resume path
     after a dropped connection); an already-finalized session comes back
     with `finalized: true`.
  2. `PUT /v1/uploads/{uploadId}/files/{fileIdx}/chunks/{chunkIdx}` — one
     fixed 8 MB slice (`chunkSize` from init). Idempotent: a re-PUT
     overwrites the same slice.
  3. `POST /v1/uploads/{uploadId}/finalize` — verifies size + SHA-256 per
     file (422 with the missing byte count if incomplete, so the client can
     re-PUT the missing chunks), assembles each file from its `.part`
     slices, and stores the session. Finalizing twice is a no-op.
     Files land in `<media-root>/<patient_id>/<session_id>/`.
  Limits: 512 MB per file, 1 GB per upload, ≤4 files per upload.
  The device never deletes local copies; the server is a replica.
- **`/`** serves the web UI shell; it contains no patient data.
- **Identity:** the bearer token identifies the patient; the batch's
  `patientId` must match it (403 otherwise). `sessionId` (a device-minted
  UUID) is per-record.
- **Idempotency:** each game table has `UNIQUE (patient_id, session_id)`;
  inserts are `ON CONFLICT DO NOTHING`. Re-POSTing a batch after a network
  failure is a no-op (`"skipped"` counts the duplicates) — this is what makes
  naive retry-safe batching on flaky Wi-Fi safe (SCORE-DB §6.2).
- **Atomicity:** if any record in a batch is invalid (unknown game, bad
  `apiVersion`, malformed payload), the *whole batch* is rejected with 400
  and nothing is stored; the client retries the batch unchanged.
- **Scores are recomputed server-side** from the raw metrics
  (Game1: `avg(maxAngles) − avg(minAngles)`, etc.), matching the Android
  entities — the server never trusts client-computed numbers.
- **Payloads mirror the mobile table rows** (SCORE-DB §6.3 contract: field
  names are the cross-language contract). Required fields are validated;
  unknown extra fields are tolerated and preserved. Every record is also
  stored **verbatim** in the table's `payload` JSON column, so a whole row is
  never lost to schema drift.
- **Timestamps:** epoch milliseconds, UTC.
- **Versioning:** `"apiVersion": 1`; unknown versions are rejected with a
  clear error (SCORE-DB §6.4).
- Mapped games in v0: **Game1**, **Game5** (the two typed Android entities).
  More mappings are added in `models.py` + `db.py` (see below).

## Security model

The server is exposed to the internet, so:

- **No registration endpoint.** Patients/tokens are minted out-of-band via the
  CLI (`create-patient`, `create-read-token`), eliminating an unauthenticated
  attack surface.
- **Opaque bearer tokens** (`phr_` + 256 bits of entropy) sent as
  `Authorization: Bearer …`. Only the **sha256 hash** is stored — a DB leak
  does not leak working credentials.
- **Tokens are revocable** per patient (`disable-patient`) and per read token
  (`disable-read-token`), e.g. a lost device / laptop.
- **Two token classes, no overlap:** patient tokens grant write-only
  (`POST /v1/scores`, the `/v1/uploads/*` video-upload protocol); read tokens
  grant read-only (`/v1/patients…`, including media listing/download).
  Neither works on the other's endpoints, so a stolen read token cannot
  submit data or pull recordings, and a leaked device token cannot browse
  patient history.
- Batch `patientId` is cross-checked against the token (403 on mismatch).
- Unauthenticated `/healthz` and `/` leak nothing: `/` is a static shell with
  no data; all patient data requires a read token.
- When self-hosting: terminate **TLS** at a reverse proxy (Caddy/nginx) in
  front of `score-server serve --host 0.0.0.0`; the app should only ever post
  over `https`.

## Adding a new game (e.g. Game3)

1. `db.py` — add a `CREATE TABLE IF NOT EXISTS game3_…` to `SCHEMA`
   (same envelope columns as `game1_results`: `patient_id`, `session_id`,
   `start_time`, `end_time`, `score`, `max_score`, `min_score`, `num_rounds`,
   `payload`, `received_at`, `UNIQUE (patient_id, session_id)`, plus the
   game's metric columns as JSON-text).
2. `models.py` — add a payload model (camelCase aliases matching the
   Android/Unity field names, with `score`/`maximizing_score`/
   `minimizing_score` properties mirroring the Android entity), register it
   in `GAMES` and `_METRIC_COLUMNS`.
3. Bump nothing else — the dispatcher picks it up. Add a test in `tests/`.

## Tests

```sh
uv run pytest
```

27 tests: auth (missing/invalid token, disabled patient, patient mismatch),
round-trips for both games with score semantics, idempotent retry, atomic
batch rejection, apiVersion gating, health endpoint, web UI read API
(read-token auth, per-finger session ordering, time filtering, token
revocation, hash non-leakage), and the video media store (chunked upload
round-trip with SHA-256 verification, incomplete finalize → 422 → resume,
digest mismatch → 422, auth/ownership, name and size limits, read API with
Range streaming).

## Not in v0 (later)

- Multi-game charts in the web UI (Game 1 min/max angles are available from
  the same sessions endpoint; the UI currently renders Game 5 per-finger only)
- CSV export, print-ready reports

> The Android client is done (`AndroidApp/app/src/main/java/com/example/phl/sync/`):
> `ScoreSyncWorker` (WorkManager, 15-min periodic + after-game one-shot, OkHttp)
> POSTs the batch shape above, and `VideoSyncWorker` (same scheduling pattern)
> runs the `/v1/uploads/*` protocol for the eye-tracking / reading recordings
> (`data/video/VideoSessionRecord` tracks each run in Room). Credentials are
> hardcoded per tablet in `SyncConfig.kt` (URL, patientId, obfuscated token —
> regenerate the token constant with `SyncConfig.obfuscate()`).
- `raw_score_records`-style raw JSON fallback table (no unmapped games are
  sent by the app yet)
- Alembic migrations (schema is still young; `SCHEMA` + explicit migration
  code when it stabilizes)
