# PHL Score Server (v0)

The planned Python backend from **SCORE-DB.md §6**: the destination for the
Android app's one-way score sync. Devices POST finished, immutable session
records; the server is the archive. No query endpoints yet (a frontend/report
layer is a later effort) — the SQLite file is the source you can inspect.

- **Stack:** FastAPI + Pydantic + stdlib `sqlite3` (WAL mode). No ORM.
- **Managed with:** `uv` (this directory is its own project, separate venv).
- **Deploy shape:** single-deployment, single-writer. Local-only for now;
  self-hosted later (bind `--host 0.0.0.0` behind a TLS-terminating reverse
  proxy when it goes public).

## Quickstart

```sh
cd score_server
uv sync

# 1. Create a patient. The token is printed ONCE (only its sha256 is stored).
uv run score-server create-patient --name "Patient A"

# 2. Run the server (default: 127.0.0.1:8731)
uv run score-server serve

# 3. Push a batch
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

## CLI

| Command | Purpose |
|---|---|
| `score-server serve [--host H --port P]` | run the HTTP server |
| `score-server create-patient [--name N]` | mint a `patientId` + bearer token (shown once) |
| `score-server list-patients` | show patients, status, last-seen device |
| `score-server disable-patient <id>` / `enable-patient <id>` | kill/reinstate a token |

All commands accept `--db <path>`; `score-server` also reads `SCORE_DB_PATH`.

## Configuration

| Setting | Default | Override |
|---|---|---|
| DB path | `score_server/data/scores.db` (repo dir, gitignored; resolved relative to the package, not CWD) | `SCORE_DB_PATH` env var or `--db` flag |
| Bind host / port | `127.0.0.1` / `8731` | `serve --host --port` |

## Wire format & semantics

- `POST /v1/scores` — the only data endpoint. `GET /healthz` is unauthenticated
  (for uptime checks).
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
  CLI (`create-patient`), eliminating an unauthenticated attack surface.
- **Opaque bearer tokens** (`phr_` + 256 bits of entropy) sent as
  `Authorization: Bearer …`. Only the **sha256 hash** is stored — a DB leak
  does not leak working credentials.
- **Tokens are revocable** per patient (`disable-patient`), e.g. a lost
  device.
- Batch `patientId` is cross-checked against the token (403 on mismatch).
- Unauthenticated `/healthz` leaks nothing (version + status only).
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

12 tests: auth (missing/invalid token, disabled patient, patient mismatch),
round-trips for both games with score semantics, idempotent retry, atomic
batch rejection, apiVersion gating, health endpoint.

## Not in v0 (later)

- Query/report endpoints + frontend

> The Android client is done (`AndroidApp/app/src/main/java/com/example/phl/sync/`):
> `ScoreSyncWorker` (WorkManager, 15-min periodic + after-game one-shot, OkHttp)
> POSTs the batch shape above; credentials are hardcoded per tablet in `SyncConfig.kt`
> (URL, patientId, obfuscated token — regenerate the token constant with
> `SyncConfig.obfuscate()`).
- `raw_score_records`-style raw JSON fallback table (no unmapped games are
  sent by the app yet)
- Alembic migrations (schema is still young; `SCHEMA` + explicit migration
  code when it stabilizes)
