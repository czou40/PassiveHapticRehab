# Score Database Specification (SCORE-DB)

**Status:** Design spec — being implemented incrementally (Game 5 ingest + typed table + migrations + fallback capture + device→server sync are in; server lives in `score_server/`)
**Scope:** Local score storage in the Android app (Room), cross-game query model, and sync to a server (planned, Python)

---

## 1. Goals

- Persist every completed game session locally on the device, typed and queryable.
- Support per-game metrics (each game scores differently) *and* an app-wide "what happened on this patient over time" view.
- Keep the design sync-friendly: local records must be transferable to a server (Python backend, planned) without reshaping the data.
- Never lose patient history (see §7 on migrations).

## 2. Non-goals

- Real-time multi-device sync (single patient, one device assumed for now).
- A unified SQL "score table" that normalizes all games into one schema.
- Server-side analytics/ML in this spec (server is a separate effort; this doc only defines the contract it receives).
- Multi-clinic scaling / moving the server off SQLite — single-deployment, single-writer is the assumed shape; if that ever changes, storage is a follow-up spec, not a constraint on this one.

## 3. Current state (what exists today)

| Layer | Location | State |
|---|---|---|
| Score types (Unity) | `UnityGame/Assets/Scripts/GameManager.cs` | `GameScore` + `SimpleScore`, `Game1Score`, `Game3Score`, `Game5Score` |
| Unity → Android transport | `GameManager.sendCompoundScore` → `DataSender` string `sendCompoundScore\|<Game>\|<json>` | Works |
| Android ingest | `AndroidApp/.../utils/UnityAPI.kt` → `saveGameResult` → `GameResultMapper` registry | `Game1` + `Game5` mapped to typed entities; unmapped games log loudly and are captured as `RawScoreRecord` (§4.5) |
| Local storage | `AndroidApp/.../data/AppDatabase.kt` (Room, v14) | One table per test type; `ShoulderExtensionFlexionResult`, `Game5FingerTapResult`, `RawScoreRecord`; sync bookkeeping columns (`sessionId`, `synced`, `syncTimestamp`) |
| Server sync | `score_server/` (Python, FastAPI) + `AndroidApp/.../sync/` (WorkManager worker) | `POST /v1/scores`, bearer-token auth, idempotent upsert on `(patientId, sessionId)`; Game1 + Game5 only |
| Common shape | `IUnityGameResult` interface (`id`, `startTime`, `endTime`, `score`, `maximizingScore`, `minimizingScore`) | Implemented by `ShoulderExtensionFlexionResult`, `Game5FingerTapResult` |
| Migrations | `AppDatabase` | Explicit `Migration(11→12)` (Game5 table) and `(12→13)` (raw fallback table); destructive fallback is debug-only; v13 schema exported to `AndroidApp/app/schemas/` |
| Tests | `AppDatabaseMigrationTest` (Robolectric) | Opens DB at v11, migrates to v13, asserts row counts unchanged; covers Game5 + raw capture round-trips |

## 4. Core design decisions

### 4.1 One table per game (NOT one universal score table)

Each game gets its own Room entity because the data shapes are genuinely different:

| Game | Core metrics |
|---|---|
| Game 1 (shoulder ext/flex) | `minAngles: List<Double>`, `maxAngles: List<Double>` (per round) → score = avg max − avg min |
| Game 2 | Same family as Game 1 (movement-range based) |
| Game 3 (finger flexion) | Flexion count per round |
| Game 5 (finger tap speed) | Tap count / taps-per-time per round |

A single shared table would mean nullable columns or an opaque JSON blob column, which sacrifices type safety and per-metric queries (e.g., "trend of max extension angle over 8 weeks"). Typed per-game tables keep each game's metrics first-class.

### 4.2 Common shape at the Kotlin layer, not the SQL layer

All game entities implement `IUnityGameResult`:

```kotlin
interface IUnityGameResult {
    val id: Long            // local PK (auto-generated)
    val startTime: Long     // epoch millis
    val endTime: Long       // epoch millis
    val score: Double       // the game's headline number
    val maximizingScore: Double  // higher-is-better component (for charts)
    val minimizingScore: Double  // lower-is-better component
}
```

Cross-game views (progress dashboard, doctor report) do **not** use SQL views. Instead, a code-level projection maps each entity into a uniform record:

```kotlin
data class ScoreRecord(
    val game: Game,            // app-wide enum, stable string names
    val sessionId: String,     // UUID, stable across devices (see §6.1)
    val patientId: String,     // see §6.2
    val startTime: Long,
    val endTime: Long,
    val score: Double,
    val detail: GameDetail     // sealed type: Game1Detail, Game3Detail, Game5Detail, ...
)
```

This is the single model both the UI and the sync layer consume. Room `@View`s are possible but add migration surface for no benefit at this data volume.

### 4.3 Ingest dispatcher: one mapping table, one place

Replace the duplicated string `when` blocks with a single registry:

```kotlin
object GameResultMapper {
    // game name (must match Unity `Game` enum.ToString()) ->
    // deserializer to a concrete IUnityGameResult + its DAO supplier
    fun map(game: String): (String) -> IUnityGameResult?
    fun daoFor(entity: IUnityGameResult): BaseUnityGameResultDao<out IUnityGameResult>?
}
```

Rules:
- Unity `Game` enum names are the wire format; they are a cross-language contract — rename only with a version bump.
- Unmapped games must log loudly (not just fall through) and still be saved as a `RawScoreRecord` (see §4.5) so no session is lost because a mapping wasn't added.

### 4.4 Per-game DAOs

Each entity gets a DAO extending the existing base:

```kotlin
interface BaseUnityGameResultDao<T : IUnityGameResult> {
    @Insert suspend fun insert(result: T): Long
    @Query("SELECT * FROM <table> WHERE endTime BETWEEN :from AND :to ORDER BY endTime")
    suspend fun queryBetween(from: Long, to: Long): List<T>
    // sync helpers (§6):
    @Query("SELECT * FROM <table> WHERE synced = 0 ORDER BY endTime")
    suspend fun unsynced(): List<T>
    @Query("UPDATE <table> SET synced = 1, syncTimestamp = :ts WHERE sessionId = :sid")
    suspend fun markSynced(sid: String, ts: Long)
}
```

(Exact SQL adjusted per table; `synced`/`syncTimestamp` columns added in the migration that introduces §6.2.)

### 4.5 Fallback capture

When a game has no typed entity yet, save:

```kotlin
@Entity(tableName = "raw_score_records")
data class RawScoreRecord(
    val sessionId: String,
    val game: String,
    val startTime: Long,
    val endTime: Long,
    val scoreJson: String,   // verbatim Unity JSON
    val synced: Boolean = false
)
```

This guarantees "the session happened" is never dropped by a missing mapping, and can be back-filled into a typed table later.

## 5. Entity templates (to be added)

Follow `ShoulderExtensionFlexionResult` exactly:

- `Game2Result` — same min/max-angle shape (or share the table if Game 2 is truly identical to Game 1's data — decide by checking `Game2` scene usage).
- `Game3FingerFlexionResult` — `rounds: List<FlexionRound>` or `counts: List<Double>` + derived score.
- `Game5FingerTapResult` — `tapCounts: List<Double>` (+ time windows if tap *speed* is the metric).

Each: `@Entity`, `@PrimaryKey(autoGenerate = true) val id`, `sessionId: String` (UUID, unique index), `startTime`, `endTime`, `@TypeConverters(Converters)` for list serialization, implement `IUnityGameResult`, registered in `AppDatabase` (version bump + real migration).

## 6. Server sync (Python backend, planned)

> Language choice: Python over Rust was chosen for long-term maintainability — the project's other tooling (MediaPipe analysis scripts, data processing) is already Python, the team can iterate on the server without a compile-heavy toolchain, and at this data volume (small batches of finished session records) Rust's performance advantages buy nothing.

### 6.1 Is this architecture conducive to a Python server? — Yes, for three reasons

1. **JSON is already the wire format.** Unity serializes `GameScore` to JSON and Android deserializes it. The same JSON shape can be posted to the server — one serialization for two consumers.
2. **Per-game tables map naturally to per-game Python types.** A Python backend uses one Pydantic model per payload (e.g. `Game1Result`, `Game3Result`), dispatched under a union keyed on the `game` tag (pydantic `Union`/discriminated union, or a plain `match game:` mirroring the mobile dispatcher). There is no schema forcing a single flat payload.
3. **Small, immutable, append-only records.** Each session is a finished, immutable row inserted once. Sync is then the classic easy case: idempotent POST of new records, no CRDTs, no merge logic, no concurrent-edit conflicts.

### 6.2 Sync protocol (proposed)

- **Model:** one-way push. Device is source of truth; server is the archive/analytics store. No server→device sync needed yet.
- **Identity:** server assigns nothing. The *device* mints `sessionId: UUID` at session end and `patientId` (server-issued at registration, stored in prefs) at setup. Every row (typed or raw) carries both.
- **Endpoint:** `POST /v1/scores` with batched body:

```json
{
  "patientId": "...",
  "deviceModel": "...",
  "appVersion": "...",
  "records": [
    {
      "game": "Game1",
      "sessionId": "uuid",
      "startTime": 1234567890,
      "endTime": 1234569012,
      "payload": { "minAngles": [...], "maxAngles": [...] }
    }
  ]
}
```

- **Idempotency:** server stores `(patientId, sessionId)` as a unique key; duplicate POSTs (retry after network failure) are upserts/no-ops. This is what makes naive retry-safe batching safe on flaky Wi-Fi.
- **Server side:** FastAPI + Pydantic + SQLite (via SQLAlchemy) is a natural fit. One Pydantic model per game mirroring the Unity/Android types, validated into a union keyed on `game`. SQLite schema mirrors the mobile per-game tables 1:1 (same column names), so `raw_score_records`-style JSON fallback works server-side too.
- **Client sync worker:** an Android `WorkManager` periodic job + trigger on Wi-Fi availability (app already detects connectivity for the splash):
  1. Collect `unsynced()` rows from every DAO + `raw_score_records`.
  2. Batch POST; on success `markSynced`; on failure back off and retry.
  3. Keep local rows even after sync (offline-first; local DB is the primary store, server is a replica).
- **Auth:** token minted at patient registration (server-issued, stored in `EncryptedSharedPreferences`). Keep the Wi-Fi/first-run splash flow as the trigger point for registration.

### 6.3 What must stay stable (cross-language contracts)

| Contract | Owner | Rule |
|---|---|---|
| `Game` enum string names | Unity | Wire format; change only with an API version bump |
| Per-game JSON field names | Unity (`GameScore` classes) | Mirror in Android `Gson` types and server Pydantic models |
| Timestamps | All | Epoch milliseconds, UTC |
| Score semantics (`maximizingScore` vs `minimizingScore`) | Shared | Documented per game so charts are consistent across UI and server dashboards |

### 6.4 Versioning

Add `"apiVersion": 1` to the POST body. When any `GameScore` class changes shape, bump it; the server rejects unknown versions with a clear error instead of silently mis-parsing.

## 7. Migrations (must fix before clinical use)

⚠️ `AppDatabase` currently uses `fallbackToDestructiveMigration()` — every entity added per §5 bumps the version and **wipes all patient history**.

- Replace with explicit `Migration(11→12, ...)`, `(12→13, ...)` etc. (each migration = `CREATE TABLE` for the new entity + `synced`/`syncTimestamp` columns).
- Keep destructive fallback only behind a debug-only build flag.
- Add an app-test that opens the DB at vN, migrates to vN+1, and asserts row counts are unchanged.

## 8. Implementation checklist

- [x] `sessionId` (UUID) column on all game entities + in `IUnityGameResult` (2025-11, v14; Game1 rows backfilled at migration). `patientId` is deliberately NOT a row column: one tablet = one patient, and the patientId is a hardcoded device constant sent at batch level (§6.2 envelope); the server stamps it onto every stored row
- [x] Entities: `Game5FingerTapResult` (2025-11; `Game2Result` and `Game3FingerFlexionResult` still pending)
- [x] `RawScoreRecord` entity + DAO (fallback capture)
- [x] `GameResultMapper` registry; wire `saveGameResult` through it; loud log on unmapped game
- [ ] `ScoreRecord` projection model + per-game repositories; dashboard consumes only `ScoreRecord`
- [x] Explicit Room migrations (`11→12`, `12→13`); `fallbackToDestructiveMigration()` is debug-only
- [x] `synced`/`syncTimestamp` columns + `unsynced()`/`markSynced()` DAO methods (v14)
- [x] WorkManager sync worker (batched, idempotent POST, retry/backoff) — 15-min periodic + after-game one-shot (`ScoreSyncWorker`)
- [x] Python server: FastAPI + Pydantic models mirroring the table field names, SQLite schema mirroring mobile tables + verbatim payload archive, `(patientId, sessionId)` uniqueness (`score_server/`)
- [x] Credentials: hardcoded per tablet in `SyncConfig` (URL + patientId + XOR-obfuscated token) — tablets ship preloaded, no user-facing registration flow; tokens revocable server-side via `score-server disable-patient`
- [x] App test: migration preserves data (`AppDatabaseMigrationTest`, `./gradlew :app:testDebugUnitTest`)
