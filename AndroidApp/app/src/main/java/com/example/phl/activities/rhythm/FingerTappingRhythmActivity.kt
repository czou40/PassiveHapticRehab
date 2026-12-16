package com.example.phl.activities.rhythm

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.phl.databinding.ActivityFingerTappingRhythmBinding
import com.example.phl.utils.HandLandmarkerHelper
import com.example.phl.utils.PermissionManager
import com.google.common.util.concurrent.ListenableFuture
import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.vision.core.RunningMode
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finger Tapping **Rhythm** — a pure-Android game (no Unity).
 *
 * A line runs across the middle of the screen with an arrow pointing at its
 * centre. Icons slide in from the left, alternating a "closed" cue (that
 * finger tapping the thumb) and an "open" cue (open palm). When an icon
 * reaches the line the named finger must be tapped to the thumb or extended
 * away from it, and the icons accelerate as the session goes on.
 *
 * The session is split into four rounds — index, middle, ring, pinky — with
 * **instruction and score screens in between**, mirroring the Unity finger
 * tapping game's stage flow:
 *
 * ```
 *   pre-game overlay
 *     → hand-position screen ("hold your hand up")
 *       → [ finger instruction → 7.5 s round → finger score ] × 4
 *         → final results (distance-vs-cue graph)
 * ```
 *
 * Tracking is the app's usual MediaPipe hand pipeline: a front-camera corner
 * preview (same look as the Unity game's preview) with the landmark skeleton
 * drawn over it, and the thumb-to-fingertip distance measured in world
 * landmarks. Losing the hand pauses the round rather than scoring misses.
 *
 * Phases: [Phase.INSTRUCTIONS] → [Phase.HAND_POSITION] →
 * ([Phase.FINGER_INSTRUCTION] → [Phase.FINGER_GAME] → [Phase.FINGER_RESULT]) ×4
 * → [Phase.RESULTS].
 */
class FingerTappingRhythmActivity : AppCompatActivity(), HandLandmarkerHelper.LandmarkerListener {

    private enum class Phase {
        INSTRUCTIONS,
        HAND_POSITION,
        FINGER_INSTRUCTION,
        FINGER_GAME,
        FINGER_RESULT,
        RESULTS,
    }

    private lateinit var binding: ActivityFingerTappingRhythmBinding

    private var instructionOverlayView: ComposeView? = null
    private var phase = Phase.INSTRUCTIONS

    /** Which finger round is in progress (0-based index into [RhythmTuning.FINGERS]). */
    private var blockIndex = 0

    // Camera
    private lateinit var cameraProviderFuture: ListenableFuture<ProcessCameraProvider>
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageAnalyzer: ImageAnalysis? = null
    private var preview: Preview? = null
    private val cameraFacing = CameraSelector.LENS_FACING_FRONT

    // Hand tracking (created and run on analysisExecutor, MediaPipe's requirement)
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var handHelper: HandLandmarkerHelper? = null
    private var handVisible = false
    private var lastHandSeenAt = 0L

    /** Previous debounced state, for the hysteresis dead band between taps/opens. */
    private var lastAchieved: RequiredState? = null

    // Session bookkeeping
    private val allPrompts = ArrayList<Prompt>()
    private val samples = ArrayList<HandSample>()

    /** Cue spacing (s) reached at the end of each round, for the session log. */
    private val roundCueIntervals = ArrayList<Float>()
    private var pausedMs = 0L
    private var backgroundPaused = false
    private var errorToastShown = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            tick()
            mainHandler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFingerTappingRhythmBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideStatusBar()

        cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        binding.rhythmGameView.onFinished = { onRoundFinished() }
        binding.rhythmGameView.onPromptResolved = { updateHud() }
        binding.instructionStartButton.setOnClickListener { onStartButton() }
        binding.roundNextButton.setOnClickListener { onRoundNextButton() }
        binding.backButton.setOnClickListener { finish() }
        binding.playAgainButton.setOnClickListener { cleanupToInstructions() }

        showInstructionOverlay()
    }

    /** Adds the pre-game instruction overlay on top of the game content. */
    private fun showInstructionOverlay() {
        instructionOverlayView?.let { old ->
            (old.parent as? ViewGroup)?.removeView(old)
        }
        val overlay = ComposeView(this).apply {
            setContent {
                RhythmInstructionOverlay(
                    onBack = { finish() },
                    onBegin = {
                        instructionOverlayView?.visibility = View.GONE
                        startSession()
                    },
                )
            }
        }
        instructionOverlayView = overlay
        findViewById<ViewGroup>(android.R.id.content).addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    override fun onResume() {
        super.onResume()
        // The system can restore the bars when we return from the background.
        hideStatusBar()
        if (isInGame()) {
            if (!PermissionManager.checkAndRequestCameraPermission(this)) {
                Toast.makeText(
                    this,
                    "Camera permission is required for the finger tapping rhythm game.",
                    Toast.LENGTH_LONG,
                ).show()
                cleanupToInstructions()
                return
            }
            mainHandler.removeCallbacks(tickRunnable)
            if (backgroundPaused) {
                // Don't let the pre-background hand timestamp cause an
                // immediate false "hand lost" pause once frames resume.
                backgroundPaused = false
                lastHandSeenAt = SystemClock.elapsedRealtime()
            }
            mainHandler.postDelayed(tickRunnable, TICK_MS)
        }
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(tickRunnable)
        // The camera unbinds in the background, so freeze the round rather than
        // letting the clock (and the icons) run on without any hand input.
        if (phase == Phase.FINGER_GAME && !binding.rhythmGameView.isPaused) {
            backgroundPaused = true
            binding.rhythmGameView.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(tickRunnable)
        stopCamera()
        closeHandHelper()
        analysisExecutor.shutdown()
    }

    @Suppress("MissingSuperCall")
    override fun onBackPressed() {
        if (isInGame()) {
            AlertDialog.Builder(this)
                .setTitle("Stop the game?")
                .setMessage("The game is in progress. Stop it and start over?")
                .setPositiveButton("Stop") { _, _ -> cleanupToInstructions() }
                .setNegativeButton("Continue", null)
                .show()
        } else {
            super.onBackPressed()
        }
    }

    private fun isInGame(): Boolean = when (phase) {
        Phase.HAND_POSITION,
        Phase.FINGER_INSTRUCTION,
        Phase.FINGER_GAME,
        Phase.FINGER_RESULT,
        -> true

        else -> false
    }

    // ------------------------------------------------------------------
    // Session lifecycle
    // ------------------------------------------------------------------

    private fun startSession() {
        if (!PermissionManager.checkAndRequestCameraPermission(this)) {
            Toast.makeText(
                this,
                "Camera permission is needed to track your fingers.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        val provider = try {
            cameraProviderFuture.get()
        } catch (e: Exception) {
            Log.e(TAG, "Camera provider not ready", e)
            Toast.makeText(this, "Could not open the camera.", Toast.LENGTH_LONG).show()
            return
        }
        cameraProvider = provider

        if (!ensureHandHelper()) {
            Toast.makeText(
                this,
                "The hand tracking model could not be loaded, so the game cannot run.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        bindCamera(provider)
        if (camera == null) {
            Toast.makeText(this, "Could not open the front camera.", Toast.LENGTH_LONG).show()
            return
        }

        allPrompts.clear()
        samples.clear()
        roundCueIntervals.clear()
        pausedMs = 0L
        blockIndex = 0
        handVisible = false
        lastHandSeenAt = 0L
        lastAchieved = null
        errorToastShown = false
        binding.rhythmGameView.reset()
        binding.resultsPanel.visibility = View.GONE
        binding.previewFrame.visibility = View.VISIBLE
        binding.previewOverlay.clear()

        showHandPositionScreen()
        mainHandler.postDelayed(tickRunnable, TICK_MS)
    }

    /**
     * Builds the MediaPipe hand landmarker on [analysisExecutor] — the thread
     * the analyzer runs on. MediaPipe requires the landmarker to be created on
     * the thread that will use it.
     */
    private fun ensureHandHelper(): Boolean {
        handHelper?.let { if (!it.isClose()) return true }
        return try {
            analysisExecutor.submit<Boolean> {
                val helper = HandLandmarkerHelper(
                    context = applicationContext,
                    runningMode = RunningMode.LIVE_STREAM,
                    maxNumHands = MAX_HANDS,
                    currentDelegate = HandLandmarkerHelper.DELEGATE_GPU,
                    handLandmarkerHelperListener = this@FingerTappingRhythmActivity,
                )
                handHelper = helper
                !helper.isClose()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Hand model initialisation failed", e)
            false
        }
    }

    /**
     * Screen 1: hold the hand up. Shows the open-palm guidance over the camera
     * preview and waits for the user to press Next (mirrors Game 5's
     * "Hold your hand up so that your palm is facing the screen").
     */
    private fun showHandPositionScreen() {
        phase = Phase.HAND_POSITION
        binding.testTopBar.visibility = View.GONE
        binding.roundResultPanel.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.handGuidance.visibility = View.VISIBLE

        binding.instructionPanel.visibility = View.VISIBLE
        binding.instructionTitle.text = "Get ready"
        binding.instructionTapGroup.visibility = View.GONE
        binding.instructionArrow.visibility = View.GONE
        binding.instructionText.text =
            "Hold your hand up so that your palm is facing the screen. " +
                "Press Next when you are ready."
        binding.instructionStartButton.text = "Next"
        updateHandStatus()
    }

    /** Screen 2 (per finger): which finger is next and what to do with it. */
    private fun showFingerInstructionScreen() {
        val finger = RhythmTuning.FINGERS[blockIndex]
        phase = Phase.FINGER_INSTRUCTION
        binding.testTopBar.visibility = View.GONE
        binding.roundResultPanel.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.handGuidance.visibility = View.GONE

        binding.instructionPanel.visibility = View.VISIBLE
        binding.instructionTitle.text = finger.label
        binding.instructionTapGroup.visibility = View.VISIBLE
        binding.instructionArrow.visibility = View.VISIBLE
        binding.instructionTapIcon.setImageResource(finger.tapIconRes)
        binding.instructionText.text = if (blockIndex == 0) {
            "You have ${RhythmTuning.ROUND_DURATION_MS / 1000} seconds for this round. Answer each " +
                "cue as it reaches the line: tap your index finger to your thumb, then open it wide. Ready?"
        } else {
            "Now, let's use your ${finger.label.lowercase(Locale.US)}. You have " +
                "${RhythmTuning.ROUND_DURATION_MS / 1000} seconds. Tap it to your thumb as the cue " +
                "reaches the line, then open it wide. Ready?"
        }
        binding.instructionStartButton.text = "Start"
        updateHandStatus()
    }

    /** Starts the round for the current [blockIndex]. */
    private fun startRound() {
        phase = Phase.FINGER_GAME
        binding.instructionPanel.visibility = View.GONE
        binding.roundResultPanel.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.testTopBar.visibility = View.VISIBLE
        lastHandSeenAt = SystemClock.elapsedRealtime()
        binding.rhythmGameView.start(
            finger = RhythmTuning.FINGERS[blockIndex],
            clockOffsetMs = RhythmTuning.blockStartMs(blockIndex),
            durationMs = RhythmTuning.ROUND_DURATION_MS,
        )
        updateHud()
    }

    private fun onRoundFinished() {
        if (phase != Phase.FINGER_GAME) return
        allPrompts.addAll(binding.rhythmGameView.prompts)
        showRoundResultScreen()
    }

    /** Screen 3 (per finger): how that round went, and a button to move on. */
    private fun showRoundResultScreen() {
        val finger = RhythmTuning.FINGERS[blockIndex]
        val summary = BlockSummary.of(finger, binding.rhythmGameView.prompts)
        phase = Phase.FINGER_RESULT
        binding.testTopBar.visibility = View.GONE
        binding.instructionPanel.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.handGuidance.visibility = View.GONE

        binding.roundTitle.text =
            "${finger.label} — round ${blockIndex + 1} of ${RhythmTuning.BLOCK_COUNT}"
        binding.roundSummary.text = String.format(
            Locale.US,
            "You answered %d of %d cues in time (%.0f%%).",
            summary.correct,
            summary.total,
            summary.accuracy,
        )
        val mean = summary.meanReactionMs
        val reachedInterval = binding.rhythmGameView.cueIntervalS
        val speedLine = String.format(
            Locale.US,
            "Cue spacing reached %.2f s (started at %.2f s).",
            reachedInterval,
            RhythmTuning.START_INTERVAL_S,
        )
        binding.roundDetail.text = if (mean == null) {
            speedLine
        } else {
            String.format(Locale.US, "Mean response %.0f ms.\n%s", mean, speedLine)
        }
        roundCueIntervals.add(reachedInterval)
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "round %d (%s): correct=%d/%d level=%.2f interval=%.2fs",
                blockIndex + 1,
                finger.label,
                summary.correct,
                summary.total,
                binding.rhythmGameView.level,
                reachedInterval,
            ),
        )
        binding.roundNextButton.text = if (blockIndex < RhythmTuning.BLOCK_COUNT - 1) {
            "Jump to Round ${blockIndex + 2}"
        } else {
            "View Results"
        }
        binding.roundResultPanel.visibility = View.VISIBLE
    }

    private fun onStartButton() {
        when (phase) {
            Phase.HAND_POSITION -> showFingerInstructionScreen()
            Phase.FINGER_INSTRUCTION -> startRound()
            else -> Unit
        }
    }

    private fun onRoundNextButton() {
        if (phase != Phase.FINGER_RESULT) return
        if (blockIndex < RhythmTuning.BLOCK_COUNT - 1) {
            blockIndex += 1
            showFingerInstructionScreen()
        } else {
            finishSession()
        }
    }

    private fun finishSession() {
        phase = Phase.RESULTS
        mainHandler.removeCallbacks(tickRunnable)
        stopCamera()
        closeHandHelper()
        binding.testTopBar.visibility = View.GONE
        binding.instructionPanel.visibility = View.GONE
        binding.roundResultPanel.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.previewFrame.visibility = View.GONE
        binding.previewOverlay.clear()
        showResults()
    }

    /** Tears everything down and returns to the instruction panel. */
    private fun cleanupToInstructions() {
        mainHandler.removeCallbacks(tickRunnable)
        stopCamera()
        closeHandHelper()
        binding.rhythmGameView.reset()
        allPrompts.clear()
        samples.clear()
        roundCueIntervals.clear()
        pausedMs = 0L
        blockIndex = 0
        handVisible = false
        lastHandSeenAt = 0L
        lastAchieved = null
        phase = Phase.INSTRUCTIONS
        binding.testTopBar.visibility = View.GONE
        binding.instructionPanel.visibility = View.GONE
        binding.roundResultPanel.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.previewFrame.visibility = View.GONE
        binding.resultsPanel.visibility = View.GONE
        binding.previewOverlay.clear()
        showInstructionOverlay()
    }

    // ------------------------------------------------------------------
    // Hand presence + round clock (main thread, every TICK_MS)
    // ------------------------------------------------------------------

    private fun tick() {
        if (!isInGame()) return
        val now = SystemClock.elapsedRealtime()
        handVisible = now - lastHandSeenAt < RhythmTuning.HAND_DEBOUNCE_MS

        updateHandStatus()

        if (phase == Phase.FINGER_GAME) {
            val view = binding.rhythmGameView
            if (handVisible) {
                if (view.isPaused) {
                    view.resume()
                    binding.waitOverlay.visibility = View.GONE
                }
            } else if (!view.isPaused) {
                // Freeze rather than score cues the patient cannot answer.
                view.pause()
                view.achievedState = null
                binding.waitTitle.text = "Hand lost — show your hand"
                binding.waitBody.text =
                    "The round is paused. Keep your hand in front of the camera to carry on."
                binding.waitOverlay.visibility = View.VISIBLE
            }
            if (view.isPaused) pausedMs += TICK_MS
            updateHud()
        }
    }

    private fun updateHandStatus() {
        val status = binding.instructionHandStatus
        if (handVisible) {
            status.text = "Hand detected ✓"
            status.setTextColor(0xFF66BB6A.toInt())
        } else {
            status.text = "No hand detected — hold your hand up to the camera"
            status.setTextColor(0xFFEF5350.toInt())
        }
    }

    private fun updateHud() {
        val view = binding.rhythmGameView
        val remaining = (view.durationMs - view.localElapsedMs).coerceAtLeast(0L)
        binding.timerText.text = formatRemaining(remaining)

        val next = view.nextPendingPrompt
        binding.blockLabel.text = buildString {
            append(view.finger.label)
            if (next != null) {
                append("   ·   next: ").append(next.required.label)
            }
        }

        val resolved = view.prompts.count { it.outcome != PromptOutcome.PENDING }
        if (resolved == 0) {
            binding.accuracyText.text = ""
        } else {
            val correct = view.prompts.count { it.outcome == PromptOutcome.CORRECT }
            // Live accuracy plus the current cue spacing, so the adaptive
            // speed-up is visible to whoever is running the session.
            binding.accuracyText.text = String.format(
                Locale.US,
                "%d%%   ·   cue %.2f s",
                (correct * 100.0 / resolved).roundToInt(),
                view.cueIntervalS,
            )
        }
    }

    // ------------------------------------------------------------------
    // MediaPipe callbacks (background thread — hop to main before touching views)
    // ------------------------------------------------------------------

    override fun onHandLandmarkerResults(resultBundle: HandLandmarkerHelper.ResultBundle) {
        val result = resultBundle.results.firstOrNull() ?: return
        val world = result.worldLandmarks()

        // Extract plain coordinates here so the main thread never touches the
        // MediaPipe result object, and so the (possibly large) list is dropped
        // as soon as the frame is gone.
        val picked: Array<FloatArray>? = if (world.isEmpty()) {
            null
        } else {
            val hand = world[pickHand(result.handednesses(), world.size)]
            if (hand.size <= MAX_LANDMARK_INDEX) {
                null
            } else {
                Array(hand.size) { j ->
                    floatArrayOf(hand[j].x(), hand[j].y(), hand[j].z())
                }
            }
        }

        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            binding.previewOverlay.setResults(
                result,
                resultBundle.inputImageHeight,
                resultBundle.inputImageWidth,
                RunningMode.LIVE_STREAM,
            )
            onHandFrame(picked)
        }
    }

    override fun onHandLandmarkerError(error: String, errorCode: Int) {
        Log.e(TAG, "Hand landmarker error: $error")
        if (errorToastShown) return
        errorToastShown = true
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            Toast.makeText(this, "Hand tracking problem: $error", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * One tracked frame, on the main thread. Measures the round finger's gap
     * from the thumb in hand-span units, debounces it into a state, feeds the
     * game view, and records it for the results graph while the round runs.
     */
    private fun onHandFrame(points: Array<FloatArray>?) {
        val view = binding.rhythmGameView
        if (points == null) {
            view.achievedState = null
            return
        }

        val span = distance(points[WRIST_INDEX], points[MIDDLE_MCP_INDEX])
        if (span < MIN_SPAN) {
            // Landmarks too bunched to trust (or hand edge-on); treat as no hand.
            view.achievedState = null
            return
        }

        val gap = distance(points[THUMB_TIP_INDEX], points[view.finger.tipIndex])
        val distanceNorm = gap / span

        val state = RhythmTuning.stateFor(distanceNorm, lastAchieved)
        lastAchieved = state
        lastHandSeenAt = SystemClock.elapsedRealtime()
        view.achievedState = state

        if (phase == Phase.FINGER_GAME && !view.isPaused) {
            samples.add(HandSample(view.elapsedMs, view.finger, distanceNorm, state))
        }
    }

    /** Prefers the left hand (like the Unity finger-tapping game), else the first. */
    private fun pickHand(handednesses: List<List<Category>>, count: Int): Int {
        for (i in 0 until count) {
            val name = handednesses.getOrNull(i)?.firstOrNull()?.categoryName()
            if (name.equals("Left", ignoreCase = true)) return i
        }
        return 0
    }

    private fun distance(a: FloatArray, b: FloatArray): Float {
        val dx = a[0] - b[0]
        val dy = a[1] - b[1]
        val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    // ------------------------------------------------------------------
    // Camera
    // ------------------------------------------------------------------

    private fun bindCamera(provider: ProcessCameraProvider) {
        try {
            val selector = CameraSelector.Builder().requireLensFacing(cameraFacing).build()
            // The activity is landscape-locked, so this is normally
            // ROTATION_0; fall back defensively in case the view is not yet
            // attached to a display.
            val rotation = binding.previewView.display?.rotation ?: Surface.ROTATION_0

            // Only the 4:3 ratio: it is the closest to the models and keeps the
            // preview and the landmark overlay in step (same choice as the ball
            // test's CameraFragment).
            preview = Preview.Builder()
                .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                .setTargetRotation(rotation)
                .build()
                .also { it.setSurfaceProvider(binding.previewView.surfaceProvider) }

            imageAnalyzer = ImageAnalysis.Builder()
                .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                .setTargetRotation(rotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { analyzer ->
                    analyzer.setAnalyzer(analysisExecutor) { image ->
                        val helper = handHelper
                        if (helper == null) {
                            image.close()
                        } else {
                            helper.detectLiveStream(
                                imageProxy = image,
                                isFrontCamera = cameraFacing == CameraSelector.LENS_FACING_FRONT,
                            )
                        }
                    }
                }

            cameraProvider?.unbindAll()
            camera = provider.bindToLifecycle(this, selector, preview, imageAnalyzer)
        } catch (e: Exception) {
            Log.e(TAG, "Camera bind failed", e)
            camera = null
            stopCamera()
        }
    }

    private fun stopCamera() {
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Log.e(TAG, "Camera unbind failed", e)
        }
        camera = null
        imageAnalyzer = null
        preview = null
    }

    /**
     * Closes the landmarker on [analysisExecutor] — the thread it was created
     * on and the only one that runs it. Safe to call more than once.
     */
    private fun closeHandHelper() {
        val helper = handHelper ?: return
        handHelper = null
        if (analysisExecutor.isShutdown) {
            helper.clearHandLandmarker()
            return
        }
        try {
            analysisExecutor.submit { helper.clearHandLandmarker() }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to close the hand model", e)
            helper.clearHandLandmarker()
        }
    }

    // ------------------------------------------------------------------
    // Results
    // ------------------------------------------------------------------

    private fun showResults() {
        val session = RhythmSession(
            durationMs = RhythmTuning.TOTAL_DURATION_MS,
            prompts = allPrompts.toList(),
            samples = samples.toList(),
            pausedMs = pausedMs,
        )

        binding.resultsSubtitle.text = String.format(
            Locale.US,
            "You answered %d of %d cues in time (%.0f%%), %d of them right on the line.",
            session.correctCount,
            session.total,
            session.accuracy,
            session.onTimeCount,
        )
        binding.resultsStats.text = buildStats(session)

        if (session.pausedMs > 500L) {
            binding.resultsNote.text = String.format(
                Locale.US,
                "The game paused for about %.0fs while your hand was out of frame.",
                session.pausedMs / 1000.0,
            )
            binding.resultsNote.visibility = View.VISIBLE
        } else {
            binding.resultsNote.visibility = View.GONE
        }

        // Handy for tuning the thresholds from a real session.
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "session done: accuracy=%.0f%% cues=%d/%d onTime=%d gapRange=%.3f..%.3f " +
                    "paused=%dms samples=%d (closed<%.2f open>%.2f) reachedIntervals=%s",
                session.accuracy,
                session.correctCount,
                session.total,
                session.onTimeCount,
                session.minDistanceNorm ?: -1f,
                session.maxDistanceNorm ?: -1f,
                session.pausedMs,
                session.samples.size,
                RhythmTuning.CLOSED_BELOW,
                RhythmTuning.OPEN_ABOVE,
                roundCueIntervals.joinToString(",") { String.format(Locale.US, "%.2f", it) },
            ),
        )

        binding.resultsChart.setSession(session)
        binding.resultsPanel.visibility = View.VISIBLE
    }

    private fun buildStats(session: RhythmSession): String {
        val sb = StringBuilder()
        sb.append(String.format(Locale.US, "Score: %.0f%%", session.accuracy))
        sb.append("    ·    cues: ").append(session.correctCount).append('/').append(session.total)
        session.meanReactionMs?.let {
            sb.append(String.format(Locale.US, "    ·    mean response: %.0f ms", it))
        }
        sb.append('\n')
        val minGap = session.minDistanceNorm
        val maxGap = session.maxDistanceNorm
        if (minGap != null && maxGap != null) {
            sb.append(
                String.format(
                    Locale.US,
                    "Finger gap range: %.2f – %.2f × hand span   (closed below %.2f, open above %.2f)",
                    minGap,
                    maxGap,
                    RhythmTuning.CLOSED_BELOW,
                    RhythmTuning.OPEN_ABOVE,
                ),
            )
            sb.append('\n')
        }
        sb.append("By finger:    ")
        sb.append(
            RhythmTuning.FINGERS.joinToString("    ") { finger ->
                val accuracy = session.accuracyFor(finger)
                if (accuracy == null) {
                    "${finger.shortLabel} –"
                } else {
                    String.format(Locale.US, "%s %.0f%%", finger.shortLabel, accuracy)
                }
            },
        )
        return sb.toString()
    }

    private fun formatRemaining(ms: Long): String {
        val totalSeconds = (ms + 999L) / 1000L
        return String.format(Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    /**
     * Hides the status and navigation bars and lets the layout use the full
     * height, matching the fullscreen Unity tests. A swipe from the edge brings
     * a bar back transiently.
     */
    private fun hideStatusBar() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, binding.root).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    companion object {
        private const val TAG = "FingerTapRhythm"
        private const val TICK_MS = 100L

        /** Two hands, so the tracker can still pick the left one if both appear. */
        private const val MAX_HANDS = 2

        /** Highest landmark index used (pinky tip), for a cheap size check. */
        private const val MAX_LANDMARK_INDEX = 20

        /** Minimum wrist→middle-MCP span (world metres) for a usable hand. */
        private const val MIN_SPAN = 0.02f
    }
}
