# GAMES.md — what "make a game" means in this repo

Reference spec for agents: the current state of the games, and the conventions a
new game must follow so it looks and behaves like the others.

## Entry point: TestListActivity

Everything the user cares about starts in
`AndroidApp/app/src/main/java/com/example/phl/activities/TestListActivity.kt`
(game list = `PreviewUpperLimbTestsScreen`). Each card is a
`Test(title, description, imageRes, scene, clickAction)`:

- **Unity games** (`scene != Scene.None`): `UnityAPI.launchUnityActivity` →
  `MainUnityActivity` with a `loadScene` intent extra.
- **Pure-Android games** (`clickAction` set): explicit intent to a dedicated
  Activity.

### Current games

| Game | Engine | Launch | Instruction overlay | Results screen |
|---|---|---|---|---|
| Shoulder Extension & Flexion | Unity, `Scene.GAME_1` (Unity scene `StartScene1`) | TestListActivity card | `ShoulderExtensionFlexionOverlay` | `ProgressVisualizationActivity` (score → Room DB via `GameResultMapper`) |
| Finger Tapping – Speed | Unity, `Scene.GAME_5` (Unity scene `Game5-FingerTapSpeed`) | TestListActivity card | `FingerTapSpeedOverlay` | `Game5ProgressActivity` (score → Room DB + `ScoreSyncScheduler` sync) |
| Eye Tracking Test | Android (`EyeTrackingTestActivity`) | TestListActivity card (`clickAction`) | `EyeTrackingInstructionOverlay` | results panel inside the activity |
| Reading Test | Android (`ReadingTestActivity`) | TestListActivity card (`clickAction`) | `ReadingInstructionOverlay` | results panel inside the activity |
| Finger Tapping – Rhythm | Android (`activities/rhythm/FingerTappingRhythmActivity`) | TestListActivity card (`clickAction`) | `RhythmInstructionOverlay` | results panel inside the activity (distance-vs-cue graph) |
| Finger-to-Nose → Tablet | Android (`activities/fingernose/FingerNoseTestActivity`) | TestListActivity card (`clickAction`) | `FingerNoseInstructionOverlay` | results panel inside the activity (tap-accuracy scatter + saved video) |

(Older Unity games — `GAME_2`, `GAME_4`, etc. — are commented-out cards in the
same list.)

---

## Anatomy of a game

A "game" = **(1) instruction overlay → (2) the game itself → (3) results
screen**. All three have a shared look and shared plumbing.

### 1. Pre-game instruction overlay (the shared "system")

One Composable per game, all structurally identical. Examples:
- `FingerTapSpeedOverlay` — `activities/GameInstructionActivity.kt` (Game 5)
- `ShoulderExtensionFlexionOverlay` — `activities/unity/GameInstructionOverlay.kt`
  (shoulder; also defines the shared `getCurrentActivity()` helper)
- `EyeTrackingInstructionOverlay` / `ReadingInstructionOverlay` —
  `activities/eyetrack/InstructionOverlays.kt` (pure-Android tests)

**Layout spec (copy this exactly):**

```
Box(fillMaxSize) > Row(fillMaxSize)
├── Left panel:  weight(7f), fillMaxHeight, background(Color(0f,0f,0f,0.5f)), padding(16dp),
│   vertically centered, children centered horizontally:
│   ├── Header Row (fillMaxWidth, padding(0.dp, 24.dp), centered vertically):
│   │   ├── Back arrow: Icon(R.drawable.baseline_arrow_back_24), 32dp, tint white,
│   │   │   .clickable { activity?.finish() }  (Android tests: onBack callback → finish())
│   │   ├── Spacer(width 24dp)
│   │   └── Title: 32sp, Bold, white
│   └── Box(fillMaxSize, contentAlignment Center) > Column(centered):
│       ├── Preview: game imagery (Row of Image(s) with weight(1f).aspectRatio(1f),
│       │   ContentScale.Fit) or a wrapped custom View (AndroidView)
│       └── Caption: 24sp Bold white, centered
└── Right panel: weight(5f), fillMaxHeight, background(Color(0xFF2F8A78)), padding(16dp),
    vertically centered, children centered horizontally:
    ├── "Why Should I do this": 36sp Bold white
    ├── Spacer(16dp)
    ├── Description: 24sp white, padding(horizontal 16dp)
    ├── Spacer(24dp)
    ├── [optional options: section label 20sp Bold white padding(start 8dp) +
    │   radio rows (Material3 RadioButton, label 18sp white)]
    └── "Let's Begin!" button: Material3 Button,
        containerColor 0xFFFFC167, text "Let's Begin!" color 0xFF5B2626 32sp
        with padding(64.dp, 16.dp), whole button Modifier.padding(16.dp)
```

**Behavior:** tapping "Let's Begin!" dismisses the overlay and starts the game
(Unity: `UnityAPI.resumeGame()` + `visible = false`; Android tests: hide the
overlay view + `startTest()`). The back arrow finishes the activity.

**Wiring:**
- Unity games: `MainUnityActivity.addComposeViewToUnityFrame()` adds a
  `ComposeView` on top of the Unity frame; the overlay is chosen per-game via
  the `instructionScene` state (set from the `loadScene` intent extra in
  `onCreate`/`handleIntent`): `GAME_5 → FingerTapSpeedOverlay`,
  `GAME_1 → ShoulderExtensionFlexionOverlay`, others → no overlay.
- Android games: the activity adds a `ComposeView` with its overlay on top of
  `android.R.id.content` in a `showInstructionOverlay()` helper (see
  `EyeTrackingTestActivity`); re-called when a stopped test returns to
  instructions.

### 2. The game itself

**Unity games** run in `MainUnityActivity` (process `:Unity`):
- Scene loads via `UnityAPI.loadStartScene(scene)` — add new
  `Scene` → Unity-scene-name mappings in `UnityAPI.loadStartScene`.
- Front camera preview (640×480) bottom-right corner via `MediaPipeService`;
  a hand-guidance overlay can be shown over the preview by Unity calling
  `setHandGuidance(Boolean)` (45%-of-preview box in the upper-right third).
- Do **not** hand-edit Unity scene files — drive the editor via the `unity`
  CLI (see AGENTS.md).

**Pure-Android games** (template = `EyeTrackingTestActivity` /
`ReadingTestActivity`, both in `activities/eyetrack/`):
- `AppCompatActivity` + view binding; layout is a `FrameLayout` (black bg,
  `keepScreenOn`) of layers: the test view, `test_top_bar` (timer, top center),
  `face_chip` (top-end), `wait_overlay` ("Looking for your face…"),
  `debug_preview_frame` (240×180 camera corner preview, bottom-end), any
  action bar (e.g. `done_bar`), `results_panel`.
- Phases: `INSTRUCTIONS → WAITING_FACE → RUNNING → RESULTS`.
- Front camera via CameraX (4:3, `LENS_FACING_FRONT`), 8 Mbps MP4 via
  `VideoCapture` + `Recorder`, saved to `getExternalFilesDir(null)/<test>/`.
- Face presence via `FaceTracker` (MediaPipe pose, same pipeline as the games):
  waits for a face before starting, 800 ms debounce, writes a
  `*.face.csv` sidecar (`elapsed_ms,face_present`) aligned to the video.
- Back press during a run → "Stop test?" confirm dialog; stop tears down to
  the instructions overlay.
- Status bar is hidden (`hideStatusBar()`: `setDecorFitsSystemWindows(false)`
  + `WindowInsetsControllerCompat.hide(statusBars)`), re-applied in
  `onResume` — matches the fullscreen Unity games (Theme.PHL otherwise themes
  the status bar purple).

#### Finger Tapping – Rhythm (pure Android, no Unity, no score DB yet)

A line across the middle of the screen with an arrow at its centre. Icons slide
in from the left alternating a **closed** cue (that finger tapping the thumb —
Game 5's `finger_tap_*` artwork) and an **open** cue (`hand_outstretched`, the
same open palm used as the hand-position guidance). When an icon reaches the
line the named finger must be tapped to the thumb or extended away from it. All
the constants live in `activities/rhythm/RhythmModel.kt` (`RhythmTuning`).

**Structured as distinct phases with screens in between, like Game 5**
(`Game5Workflow`'s `*_INSTRUCTION → *_GAME → ROUND_RESULT_*` sequence):

```
pre-game overlay (RhythmInstructionOverlay)
  → hand-position screen  "Hold your hand up so your palm faces the screen. Press Next."
    → for each finger (index, middle, ring, pinky):
        instruction screen  "<Finger> — tap it to your thumb, then open it wide" + Start
        round              30 s of cues; speed only rises with correct answers
        score screen       "You answered n of m cues in time (x%)" + "Jump to Round N"
      → final results (distance-vs-cue graph)
```

Every round is 30 s (`ROUND_DURATION_MS`) and its **cue speed is adaptive, not
timed**: it always starts at `START_INTERVAL_S` and rises only as cues are
answered correctly, so a struggling patient is never rushed (a patient who
gets nothing right stays at the 1.2 s starting pace for the whole round) and a
strong one is pushed (`END_INTERVAL_S` is the ceiling). The level resets at the
start of each round, so each finger is measured from the same baseline.
The between-round panels are plain views in the activity layout
(`instruction_panel`, `round_result_panel`) — not Compose — so the camera
preview stays visible in the corner throughout, as in the Unity game. The four
rounds share one play clock (`RhythmGameView.clockOffsetMs` = `blockStartMs`),
so the results graph renders the session as a single `TOTAL_DURATION_MS`
(4 × 30 s = 2 min) timeline with one band per finger.

- **Tracking**: a self-contained CameraX + `HandLandmarkerHelper` pipeline
  (`RunningMode.LIVE_STREAM`) in the activity, exactly like the ball test's
  `CameraFragment` — **not** `MediaPipeService`. The corner preview
  (`320×240dp`, `fillStart`, 4:3) carries the `HandLandmarkerOverlayView`
  skeleton, matching the look of Game 5's preview.
- **Metric**: thumb-tip ↔ round-finger-tip distance in world landmarks, divided
  by the wrist→middle-MCP span (hand-size independent). Hysteresis between
  `CLOSED_BELOW` / `OPEN_ABOVE` decides the achieved state; both lines are drawn
  on the results graph so they can be re-tuned from a real trace.
- **Scoring**: each icon is *correct* if the achieved state matches at the
  centreline or anywhere in the 5 % grace window just past it (`GRACE_FRAC`).
  Losing the hand **pauses** the round (icons freeze, clock stops) rather than
  scoring misses. Score = % of cues answered in time.
- **Adaptive speed**: one float `level` ∈ [0,1] (`RhythmGameView.level`) drives
  the cue speed; `RhythmTuning.levelAfterCue` moves it on every resolved cue —
  correct answers close a fixed fraction of the remaining headroom
  (`LEVEL_GAIN_ON_CORRECT = 0.10`, so ~7 hits reach 0.5 and ~22 reach 0.9) and
  misses multiply it down (`LEVEL_BACKOFF_ON_MISS = 0.85`; set to `1f` to make
  the speed a function of the cumulative correct count only).
  `RhythmTuning.intervalSecondsForLevel` converts the level to seconds between
  cues by *geometric* interpolation between `START_INTERVAL_S` and
  `END_INTERVAL_S`, i.e. the cue rate rises exponentially with the level. Those
  four constants are the whole tuning surface; the HUD shows the live cue
  spacing (`"86% · cue 0.64 s"`), each round's score screen reports the spacing
  it reached, and the session log prints `reachedIntervals=` per round.
  Reference behaviour at the shipped defaults (30 s round, per-round reset):
  always-right ≈ 0.45 s / ~50 cues, 80 % right ≈ 0.64 s, 50 % ≈ 0.75 s,
nothing right stays at 1.20 s / ~23 cues.
- **Results**: `RhythmResultsView` draws two charts on one time axis — the
  measured gap with its thresholds, and the game's cue square wave versus the
  tracked hand, with a bar per prompt spanning its centreline→grace window.
- **Not wired to the score DB yet** — `GAMES.md`'s score-tracking checklist
  (Room entity + `GameResultMapper` + sync + server table) is deliberately
  skipped until the game is signed off on device.

### Finger-to-Nose → Tablet (pure Android, no Unity, no score DB yet)

Patient sits back with the tablet on a table an arm's length away, holds one
hand out in front of the front camera, and repeats a two-step reach: **touch
the nose, then tap the moving target**. Two stages, one per hand — the right
hand first, then the left — with four targets per stage (eight in all). Each
stage opens with a one-screen intro (which doubles as the previous hand's
summary and as the pause for swapping hands) and then runs straight through.
Constants live in `activities/fingernose/FingerNoseModel.kt`
(`FingerNoseTuning`).

```
pre-game overlay (FingerNoseInstructionOverlay)
  → get-ready screen  "Sit back… hold your hand out"; gates Start on face + hand
    → two stages, one hand each (right, then left):
         stage intro → 4 × ["Touch your nose" → "Now tap the target"]
      → final results (tap-accuracy scatter + video)
```

- **Tracking**: two MediaPipe tasks fanned out from **one** rotated/flipped
  bitmap in a single CameraX `ImageAnalysis` analyzer — the app's usual
  `HandLandmarkerHelper` (LIVE_STREAM, GPU) and `PoseLandmarkerHelper`
  (LIVE_STREAM, CPU, `pose_landmarker_lite`). The CPU delegate keeps the two
  tasks off the same GPU context. Neither helper's `detectLiveStream` is used
  (it closes the `ImageProxy`); the activity calls their public
  `detectAsync(mpImage, frameTime)` after doing the stride-aware
  `ImageProxy` → `Bitmap` conversion itself (the same fix `FaceTracker`
  documents).
- **Nose touch**: distance from the pose nose landmark (0) to the hand index
  fingertip (8), in image pixels, **divided by the inter-ocular distance**
  (pose landmarks 2 and 5) so it is scale-free. A touch registers when it
  drops below `NOSE_TOUCH_FACTOR` (0.9 eye-widths), with `NOSE_RELEASE_FACTOR`
  (1.6) hysteresis so one touch cannot refire while the hand trembles. Tune
  from the gap range the results screen and Logcat report.
- **Target**: one drawn target, a 90 dp visible radius (easy to hit), scored
  against a hidden 30 dp ideal radius — the split the brief asks for: a
  forgiving touch target, a real accuracy number. The target sits **dimmed**
  until the nose touch registers, then lights up, pulses and jumps to a new
  random spot. A ring around it fills as the fingertip closes on the nose, so
  there is feedback before the touch registers. The scored ideal radius is
  never drawn during play (only on the results scatter). Random placement is
  rejection-sampled away from the camera preview's rectangle, which the
  activity measures and hands to the view (`setAvoidRect`), so a target can
  never end up hidden under the preview.
- **Feedback**: a top-center banner says what to do next ("Touch your nose" /
  "Now tap the target"), a green flash + tick fires on the nose touch, and a
  line under the banner appears if the face or hand is out of frame.
- **Recording**: front-camera video (no audio), 8 Mbps, saved to
  `getExternalFilesDir(null)/finger_nose/FingerNoseTest_<stamp>.mp4`; the
  "Open video" button on the results screen plays it through the existing
  `.eyetracking.files` FileProvider (path added to
  `res/xml/eye_tracking_files.xml`).
- **Preview**: the rhythm game's 320×240 corner preview, but with
  `FingerNoseOverlayView` — hand skeleton plus nose/eye marks and the
  nose→fingertip line, which turns green inside the threshold.
- **Aspect ratio gotcha (do not "tidy" this)**: `Preview`, `VideoCapture`
  and `ImageAnalysis` are all pinned to **16:9** with a shared
  `ResolutionSelector`, and `PreviewView` uses `scaleType="fillStart"` to
  match the overlay's `max()` scaling. The overlay maps normalised *analysis*
  coordinates onto the preview, which is only valid when all three show the
  same field of view. Left alone, `Preview` follows `VideoCapture`'s 16:9
  while `ImageAnalysis` silently falls back to 4:3 (a narrower field of view),
  and the skeleton is drawn offset — the hand appears ~15 % to one side. The
  rhythm game never hits this because it has no `VideoCapture`.
- **Results**: `FingerNoseResultsView` draws a top-down scatter of every tap
  relative to its target centre (dashed = visible edge, green = ideal radius),
  with per-hand mean offset, mean response time, on-target % and the observed
  nose-gap range.
- **Not wired to the score DB yet**, matching the rhythm game — the
  score-tracking checklist is deliberately skipped until the game is signed
  off on device.

### 3. Results screen
**Unity games** end by sending `"sendCompoundScore|GameN|{json}"` through
`UnitySendMessage` → `MainUnityActivity.receiveCommand` →
`UnityAPI.processCommand` → parsed & saved to Room via `GameResultMapper`
(unmapped games fall back to a `RawScoreRecord` so no session is lost) →
`ScoreSyncScheduler.triggerAfterGame` (score server sync) → results screen:
- `Game1` → `ProgressVisualizationActivity`
- `Game5` → `Game5ProgressActivity` (`Game5ProgressActivity.launch(this, json)`)
- unmapped → no results screen yet (logged)

**Shared results look** (used by `Game5ProgressActivity` and both Android
tests' `results_panel`):
- background `@color/results_background` = `#FF20A086`; padding 20dp (top 44dp)
- header row: 140dp `doc_avatar_ok` + headline 34sp Bold white + subtitle
  `#B2DFDB` 17sp
- details in the middle (16–20sp white / `#B2DFDB`)
- buttons bottom-right: `0xFF00897B` background, white 20sp text, min height
  56dp (e.g. "Open video"); final back button min width 220dp
  (`@string/progress_game5_back`)

## Score tracking: wiring a game into the score DB

Full design lives in `SCORE-DB.md` (one typed table per game, offline-first,
idempotent device→server sync). This section is the mechanical checklist for
making a new game's scores flow end-to-end:

```
Unity "sendCompoundScore|GameN|{json}"
  → MainUnityActivity.receiveCommand → UnityAPI.processCommand → saveGameResult
  → GameResultMapper (typed entity + DAO, or RawScoreRecord fallback)
  → Room (AppDatabase) + ScoreSyncScheduler.triggerAfterGame
  → ScoreSyncWorker → POST /v1/scores
  → score_server (GAMES dispatch → per-game SQLite table, upsert on (patient_id, session_id))
```

### Android side

1. **Gson DTO** in `data/unity/` mirroring the Unity `GameScore` JSON field
   names exactly (they are the cross-language wire contract, e.g.
   `Game5ScoreDto.kt`).
2. **Room entity** in `data/unity/` following `Game5FingerTapResult`:
   `@Entity(tableName = "gameN_...")` with a unique index on `sessionId`;
   columns = per-game metrics + `sessionId: String` (device-minted UUID) +
   `startTime`/`endTime` (epoch ms UTC) + `@PrimaryKey(autoGenerate = true)
   val id: Long = 0` + `synced: Boolean = false` + `syncTimestamp: Long = 0`;
   implement `IUnityGameResult` (`score`, `maximizingScore`, `minimizingScore`
   — document the per-game semantics in the KDoc).
3. **DAO** extending `BaseUnityGameResultDao<T>` (gives you `insert`,
   `queryBetween`, `unsynced()`, `markSynced()`); register the entity + DAO in
   `AppDatabase` (version bump — currently **v14** — with an explicit
   `Migration`, e.g. `14→15`; the destructive fallback is debug-only). Export
   the schema to `app/schemas/` and extend `AppDatabaseMigrationTest` so it
   still migrates v11 → new version with rows intact
   (`./gradlew :app:testDebugUnitTest`).
4. **Register in `GameResultMapper`** (`utils/GameResultMapper.kt`):
   - `deserializers["GameN"]`: parse the DTO, validate (non-empty, sizes match,
     `endTime > startTime` — throw `IllegalArgumentException` on bad data),
     build the entity with `sessionId = UUID.randomUUID().toString()`.
   - `daoFor`: add the `is <Entity> -> ...Dao()` branch.
   That's the whole ingest path — `saveGameResult` needs no changes, and an
   unmapped game is still captured as a `RawScoreRecord` (loud log, no lost
   sessions) until you add the mapping.
5. **Wire sync**: in `sync/ScoreBatchBuilder.build` add the new entity's
   rows to the batch (`ScoreRecordBody("GameN", it.sessionId, it)` — the
   local row is posted verbatim as `payload`), and in `sync/ScoreSyncWorker.doWork`
   fetch its `unsynced()` rows and `markSynced()` them on success.
6. **Results screen** (optional, separate from the DB path): extend the
   `when (game)` in `UnityAPI.saveGameResult` / the `Game` mapping in
   `MainUnityActivity` if the game should open a dedicated progress activity
   instead of the generic results screen.

### Server side (`score_server/`)

1. **`models.py`**:
   - add `<Game>NPayload(_Payload)` with `Field(alias="...")` matching the
     Android entity's field names (camelCase), plus properties `num_rounds`,
     `score`, `maximizing_score`, `minimizing_score` mirroring the Android
     entity's math (the server recomputes scores from the raw metrics — don't
     trust a client-sent `score`).
   - register it in the `GAMES` dict: `"GameN": ("gameN_results", <Game>NPayload)`.
   - if its metric columns differ from the existing tables, extend
     `_METRIC_COLUMNS`.
2. **`db.py`**: add `CREATE TABLE IF NOT EXISTS gameN_results` to `SCHEMA`
   mirroring `game5_results` (`patient_id`, `session_id`, `start_time`,
   `end_time`, `score`, `max_score`, `min_score`, per-metric JSON columns,
   `num_rounds`, `payload` verbatim JSON, `received_at`,
   `UNIQUE (patient_id, session_id)`), and add the table name to
   `_SCORE_TABLES` (the read-API whitelist). New tables appear automatically
   on `Database.init()`; only column *changes* to existing tables need manual
   migration.
3. **Auth/config**: nothing to change — the tablet's `patientId` + bearer
   token come from `SyncConfig` (hardcoded per tablet), and the server stamps
   `patient_id` from the authenticated patient onto every row.
4. **Tests**: add a payload-validation + upsert case in `score_server/tests/`.

### Cross-language contracts (break these and the sync silently fails)

- `Game` enum names (e.g. `"Game5"`) are the wire format on both sides —
  Unity name = Android `deserializers` key = server `GAMES` key.
- Per-game JSON field names: Unity `GameScore` = Android DTO/entity = server
  Pydantic aliases (camelCase).
- Timestamps are epoch milliseconds, UTC, and `endTime > startTime` is
  enforced on all three sides.
- Payload shape changes require an `apiVersion` bump (`SyncConfig.API_VERSION`
  ↔ server `SUPPORTED_API_VERSION`) — the server rejects unknown versions
  loudly instead of mis-parsing.
- `sessionId` is the idempotency key `(patientId, sessionId)`: duplicate
  POSTs are upserts/no-ops, so WorkManager retries are safe; local rows are
  kept even after sync (the server is a replica, never the source of truth).

---

## Colors (keep these)

| Role | Value |
|---|---|
| App baseline teal (list bg, results bg, tracking screen bg) | `0xFF20A086` |
| Instruction overlay right panel | `0xFF2F8A78` |
| Instruction overlay left panel | 50% black over the content |
| "Let's Begin!" button bg / text | `0xFFFFC167` / `0xFF5B2626` |
| Results-screen buttons | `0xFF00897B` |
| Results subtitles/notes | `#B2DFDB` |

## Checklist: "make a game"

1. **Card**: add a `Test(...)` to `PreviewUpperLimbTestsScreen` in
   `TestListActivity.kt` (icon drawable in `res/drawable`, one-line
   clinician-facing description).
2. **Engine**:
   - Unity: new `UnityAPI.Scene` entry + scene-name mapping in
     `loadStartScene`; create the Unity scene with the `unity` CLI (never
     hand-edit `.unity` files).
   - Android: new Activity + layout following the eye-tracking/reading template.
3. **Instruction overlay**: new Composable following the layout spec above
   (7/5 panels, back arrow + 32sp title, preview + 24sp caption, "Why Should I
   do this" 36sp, 24sp description, "Let's Begin!"); wire it where its engine
   shows overlays (see "Wiring"). "Let's Begin!" dismisses + starts the game.
4. **Results**: match the shared results look; Unity games must send
   `sendCompoundScore|GameN|{json}` at the end.
5. **Score DB**: wire the score through per
   "Score tracking: wiring a game into the score DB" (entity + DAO +
   `GameResultMapper` + sync on the Android side; `GAMES` entry + SQLite table
   on the server). Untyped games still land in `raw_score_records` but are
   invisible to sync and dashboards until mapped.
6. **Verify**: `cd AndroidApp && ./gradlew compileDebugKotlin` passes; refresh
   the graft index with `graft build` after big changes.

## Gotchas

- `adb` is not on PATH — use
  `/Users/jacksonholbrook/Library/Android/sdk/platform-tools/adb`.
- `Theme.PHL` themes the status bar purple; any non-fullscreen Activity must
  hide it (see "hideStatusBar") or the purple banner shows.
- Unity result JSON: enum `game` field may serialize as name (`"Game5"`) or
  ordinal (`5`) depending on the Unity build — `MainUnityActivity` handles
  both when mapping to results screens.
- The `:Unity` process means `MainUnityActivity` runs in a separate process
  from the Android-native activities.
