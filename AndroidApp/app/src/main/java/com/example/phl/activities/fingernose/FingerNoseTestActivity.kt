package com.example.phl.activities.fingernose

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.phl.databinding.ActivityFingerNoseTestBinding
import com.example.phl.utils.HandLandmarkerHelper
import com.example.phl.utils.PermissionManager
import com.example.phl.utils.PoseLandmarkerHelper
import com.google.common.util.concurrent.ListenableFuture
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.vision.core.RunningMode
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Finger-to-Nose → Tablet — a pure-Android game (no Unity).
 *
 * ```
 *   pre-game overlay
 *     → get-ready screen ("sit back, hold your hand out")
 *       → two stages, one hand each (right, then left):
 *            stage intro → 4 × [ touch your nose ] → [ tap the moving target ]
 *         → final results (tap-accuracy scatter + video)
 * ```
 *
 * Tracking is two MediaPipe tasks running off one camera frame: the app's
 * usual hand landmarker (index fingertip) and the pose landmarker (nose and
 * eyes). A nose touch is the fingertip coming within a generous multiple of
 * the patient's inter-ocular distance of the nose tip — see
 * [FingerNoseTuning.NOSE_TOUCH_FACTOR].
 *
 * The target is large and easy to hit; what is scored is where inside it the
 * tap landed, measured against a hidden ideal radius. A nose touch *arms* the
 * target, which is when it lights up and jumps to a new random spot — until
 * then it sits dimmed behind the "touch your nose" banner.
 *
 * The session is recorded as video (front camera, saved under
 * `getExternalFilesDir(null)/finger_nose/`), like the reading test. Not wired
 * to the score DB yet, matching the rhythm game.
 */
class FingerNoseTestActivity : AppCompatActivity(),
    HandLandmarkerHelper.LandmarkerListener,
    PoseLandmarkerHelper.LandmarkerListener {

    private enum class Phase { INSTRUCTIONS, GET_READY, HAND_INTRO, RUNNING, RESULTS }

    /** Which half of a trial the patient is on. */
    private enum class Stage { AWAIT_NOSE, AWAIT_TARGET }

    private lateinit var binding: ActivityFingerNoseTestBinding

    private var instructionOverlayView: ComposeView? = null
    private var phase = Phase.INSTRUCTIONS
    private var stage = Stage.AWAIT_NOSE

    /** Whole-session trial cursor (0..[FingerNoseTuning.TRIAL_COUNT]). */
    private var trialIndex = 0

    /** Which hand's stage is in progress (0-based into [FingerNoseTuning.STAGES]). */
    private var stageIndex = 0

    /** Guards against one nose touch firing repeatedly while the hand trembles. */
    private var noseLatched = false
    private var noseTouchedAtMs = 0L
    private var lastNoseGapNorm = Float.NaN

    private val results = ArrayList<TrialResult>()

    // Camera / recording
    private lateinit var cameraProviderFuture: ListenableFuture<ProcessCameraProvider>
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageAnalyzer: ImageAnalysis? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var videoRecorder: Recorder? = null
    private var recording: Recording? = null
    private var recordingFailed = false
    private var videoFile: File? = null

    // Tracking (built and used on [analysisExecutor] — MediaPipe's requirement)
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var handHelper: HandLandmarkerHelper? = null
    private var poseHelper: PoseLandmarkerHelper? = null

    private var lastHandAt = 0L
    private var lastFaceAt = 0L
    private var latestHands: List<TrackedHand> = emptyList()
    private var latestNose: FloatArray? = null
    private var latestEyeL: FloatArray? = null
    private var latestEyeR: FloatArray? = null
    private var analysisW = 1
    private var analysisH = 1

    // Session clock (advances only while running and in the foreground, so it
    // stays aligned with the video).
    private var activeMs = 0L
    private var lastTickAt = 0L
    private var backgroundPaused = false
    private var readySince = 0L
    private var errorToastShown = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            tick()
            if (phase == Phase.GET_READY || phase == Phase.HAND_INTRO || phase == Phase.RUNNING) {
                mainHandler.postDelayed(this, FingerNoseTuning.TICK_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFingerNoseTestBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideStatusBar()

        cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        binding.gameView.onTargetTapped = { x, y -> onTargetTapped(x, y) }
        binding.startButton.setOnClickListener { onStartPressed() }
        binding.skipCheckButton.setOnClickListener { beginRun() }
        binding.stageStartButton.setOnClickListener { beginStageTrials() }
        binding.stopButton.setOnClickListener { confirmStop() }
        binding.openVideoButton.setOnClickListener { videoFile?.let { openVideo(it) } }
        binding.playAgainButton.setOnClickListener { cleanupToInstructions() }
        binding.backButton.setOnClickListener { finish() }

        showInstructionOverlay()
    }

    /** Adds the pre-game instruction overlay on top of the test content. */
    private fun showInstructionOverlay() {
        instructionOverlayView?.let { old -> (old.parent as? ViewGroup)?.removeView(old) }
        val overlay = ComposeView(this).apply {
            setContent {
                FingerNoseInstructionOverlay(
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
        hideStatusBar()
        if (!isInGame()) return
        if (!PermissionManager.checkAndRequestCameraPermission(this)) {
            Toast.makeText(
                this,
                "Camera access is required for the finger-to-nose test.",
                Toast.LENGTH_LONG,
            ).show()
            cleanupToInstructions()
            return
        }
        mainHandler.removeCallbacks(tickRunnable)
        if (backgroundPaused) {
            // Don't let pre-background timestamps cause a false "not detected"
            // the moment frames resume.
            backgroundPaused = false
            lastTickAt = 0L
            val now = SystemClock.elapsedRealtime()
            lastHandAt = now
            lastFaceAt = now
            try {
                recording?.resume()
            } catch (e: Exception) {
                Log.e(TAG, "Recording resume failed", e)
            }
        }
        mainHandler.postDelayed(tickRunnable, FingerNoseTuning.TICK_MS)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(tickRunnable)
        // The camera unbinds in the background, so freeze the clock and pause
        // the recording together (keeps the video aligned with trial times).
        // A stage-intro screen still has the camera bound and the recorder
        // running, so it counts too.
        if ((phase == Phase.RUNNING || phase == Phase.HAND_INTRO) && !backgroundPaused) {
            backgroundPaused = true
            lastTickAt = 0L
            try {
                recording?.pause()
            } catch (e: Exception) {
                Log.e(TAG, "Recording pause failed", e)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(tickRunnable)
        stopRecording()
        stopCamera()
        closeHelpers()
        analysisExecutor.shutdown()
    }

    @Suppress("MissingSuperCall")
    override fun onBackPressed() {
        if (isInGame()) {
            AlertDialog.Builder(this)
                .setTitle("Stop the test?")
                .setMessage("The test is in progress. Stop it and start over?")
                .setPositiveButton("Stop") { _, _ -> cleanupToInstructions() }
                .setNegativeButton("Continue", null)
                .show()
        } else {
            super.onBackPressed()
        }
    }

    private fun isInGame(): Boolean =
        phase == Phase.GET_READY || phase == Phase.HAND_INTRO ||
            phase == Phase.RUNNING || phase == Phase.RESULTS

    // ------------------------------------------------------------------
    // Session lifecycle
    // ------------------------------------------------------------------

    private fun startSession() {
        if (!PermissionManager.checkAndRequestCameraPermission(this)) {
            Toast.makeText(this, "Camera access is needed to run this test.", Toast.LENGTH_LONG)
                .show()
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

        if (!ensureHelpers()) {
            Toast.makeText(
                this,
                "The tracking models could not be loaded, so the test cannot run.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        if (!prepareRecorder()) {
            Toast.makeText(this, "Storage is not available.", Toast.LENGTH_LONG).show()
            return
        }

        bindCamera(provider)
        if (camera == null) {
            releaseRecorder(deleteFile = true)
            Toast.makeText(this, "Could not open the front camera.", Toast.LENGTH_LONG).show()
            return
        }

        results.clear()
        trialIndex = 0
        stageIndex = 0
        stage = Stage.AWAIT_NOSE
        noseLatched = false
        lastNoseGapNorm = Float.NaN
        activeMs = 0L
        lastTickAt = 0L
        backgroundPaused = false
        readySince = SystemClock.elapsedRealtime()
        recordingFailed = false
        errorToastShown = false
        lastHandAt = 0L
        lastFaceAt = 0L
        latestHands = emptyList()
        latestNose = null

        binding.gameView.reset()
        binding.resultsPanel.visibility = View.GONE
        binding.testTopBar.visibility = View.GONE
        binding.banner.visibility = View.GONE
        binding.stagePanel.visibility = View.GONE
        binding.previewOverlay.clear()
        binding.previewFrame.visibility = View.VISIBLE
        binding.gameView.post { updateGameAvoidRect() }

        phase = Phase.GET_READY
        binding.startButton.isEnabled = false
        binding.startButton.text = "Start"
        binding.skipCheckButton.visibility = View.GONE
        binding.waitOverlay.visibility = View.VISIBLE
        mainHandler.postDelayed(tickRunnable, FingerNoseTuning.TICK_MS)
    }

    /**
     * Builds both MediaPipe landmarkers on [analysisExecutor] — the thread the
     * analyzer runs on, which is also the thread that will use them. The hand
     * model runs on the GPU (as in the other games); the pose model stays on
     * the CPU so the two tasks never contend for one GPU context.
     */
    private fun ensureHelpers(): Boolean {
        handHelper?.let { if (!it.isClose()) return true }
        return try {
            analysisExecutor.submit<Boolean> {
                val hand = HandLandmarkerHelper(
                    context = applicationContext,
                    runningMode = RunningMode.LIVE_STREAM,
                    maxNumHands = MAX_HANDS,
                    currentDelegate = HandLandmarkerHelper.DELEGATE_GPU,
                    handLandmarkerHelperListener = this@FingerNoseTestActivity,
                )
                val pose = PoseLandmarkerHelper(
                    context = applicationContext,
                    runningMode = RunningMode.LIVE_STREAM,
                    currentModel = PoseLandmarkerHelper.MODEL_POSE_LANDMARKER_LITE,
                    currentDelegate = PoseLandmarkerHelper.DELEGATE_CPU,
                    poseLandmarkerHelperListener = this@FingerNoseTestActivity,
                )
                handHelper = hand
                poseHelper = pose
                !hand.isClose() && !pose.isClose()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Model initialisation failed", e)
            false
        }
    }

    private fun prepareRecorder(): Boolean {
        val storageRoot = getExternalFilesDir(null) ?: return false
        val dir = File(storageRoot, "finger_nose").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        videoFile = File(dir, "FingerNoseTest_$stamp.mp4")
        videoRecorder = Recorder.Builder()
            .setTargetVideoEncodingBitRate(FingerNoseTuning.VIDEO_BIT_RATE_BPS)
            .build()
        return true
    }

    private fun onStartPressed() {
        val now = SystemClock.elapsedRealtime()
        val faceFresh = now - lastFaceAt <= FingerNoseTuning.FACE_STALE_MS
        val handFresh = now - lastHandAt <= FingerNoseTuning.HAND_STALE_MS
        if (!faceFresh || !handFresh) {
            Toast.makeText(
                this,
                "We need to see both your face and your hand before starting.",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        beginRun()
    }

    /** Called once face + hand have been seen. */
    private fun beginRun() {
        if (phase != Phase.GET_READY) return
        binding.waitOverlay.visibility = View.GONE
        binding.testTopBar.visibility = View.VISIBLE
        binding.banner.visibility = View.VISIBLE
        binding.previewFrame.visibility = View.VISIBLE

        activeMs = 0L
        lastTickAt = SystemClock.elapsedRealtime()
        results.clear()
        trialIndex = 0
        stageIndex = 0
        startRecording()
        startStage(0)
    }

    /**
     * Opens the stage for one hand: a short intro screen that doubles as the
     * summary of the hand just finished and as the pause for swapping hands.
     */
    private fun startStage(stage: Int) {
        stageIndex = stage
        phase = Phase.HAND_INTRO
        binding.testTopBar.visibility = View.GONE
        binding.banner.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE

        val side = FingerNoseTuning.STAGES[stage]
        binding.stageTitle.text =
            "Stage ${stage + 1} of ${FingerNoseTuning.STAGES.size} — ${side.label}"
        binding.stageBody.text = String.format(
            Locale.US,
            "Touch your nose with your %s index finger, then tap the target. " +
                "%d targets with this hand.",
            side.possessive,
            FingerNoseTuning.TAPS_PER_HAND,
        )

        val summary = stageSummary(stage - 1)
        if (summary == null) {
            binding.stageSummary.visibility = View.GONE
        } else {
            binding.stageSummary.text = summary
            binding.stageSummary.visibility = View.VISIBLE
        }

        binding.stageStartButton.text = "Start with your ${side.possessive} hand"
        binding.stagePanel.visibility = View.VISIBLE
        binding.previewFrame.visibility = View.VISIBLE
        binding.timerText.text = formatDuration(activeMs)
        binding.gameView.post { updateGameAvoidRect() }
    }

    /**
     * Tells the play area to keep targets clear of the camera preview in the
     * bottom-end corner. Both views are children of the same FrameLayout, so
     * the difference between their on-screen positions is exact.
     */
    private fun updateGameAvoidRect() {
        if (binding.gameView.width == 0 || binding.previewFrame.width == 0) return
        val gameLoc = IntArray(2)
        binding.gameView.getLocationOnScreen(gameLoc)
        val previewLoc = IntArray(2)
        binding.previewFrame.getLocationOnScreen(previewLoc)
        val left = (previewLoc[0] - gameLoc[0]).toFloat()
        val top = (previewLoc[1] - gameLoc[1]).toFloat()
        binding.gameView.setAvoidRect(
            RectF(
                left,
                top,
                left + binding.previewFrame.width,
                top + binding.previewFrame.height,
            )
        )
    }

    /** One-line result for a finished stage, or null if it has not been played. */
    private fun stageSummary(stage: Int): String? {
        if (stage < 0 || stage >= FingerNoseTuning.STAGES.size) return null
        val side = FingerNoseTuning.STAGES[stage]
        val trials = results.filter { it.side == side }
        if (trials.isEmpty()) return null
        val density = resources.displayMetrics.density
        val idealPx = FingerNoseTuning.IDEAL_RADIUS_DP * density
        val onTarget = trials.count { it.offsetPx <= idealPx }
        val mean = trials.map { it.offsetPx }.average()
        return String.format(
            Locale.US,
            "%s: %d of %d on target, mean %.0f dp from centre.",
            side.label, onTarget, trials.size, mean / density,
        )
    }

    /** Leaves the stage intro and starts this stage's targets. */
    private fun beginStageTrials() {
        if (phase != Phase.HAND_INTRO) return
        phase = Phase.RUNNING
        binding.stagePanel.visibility = View.GONE
        binding.testTopBar.visibility = View.VISIBLE
        binding.banner.visibility = View.VISIBLE
        startTrial(FingerNoseTuning.firstTrialOf(stageIndex))
    }

    /** Begins the trial at [index]: hand side, dim target, "touch your nose". */
    private fun startTrial(index: Int) {
        trialIndex = index
        stage = Stage.AWAIT_NOSE
        noseLatched = false
        lastNoseGapNorm = Float.NaN
        binding.gameView.setArmed(false)
        binding.gameView.setNoseProgress(0f)
        binding.gameView.post { binding.gameView.jumpToRandomTarget() }
        binding.trialLabel.text = String.format(
            Locale.US,
            "Stage %d of %d — %s",
            FingerNoseTuning.stageOf(index) + 1,
            FingerNoseTuning.STAGES.size,
            FingerNoseTuning.ORDER[index].label,
        )
        binding.handLabel.text = "Target ${index % FingerNoseTuning.TAPS_PER_HAND + 1} " +
            "of ${FingerNoseTuning.TAPS_PER_HAND}"
        updateBanner()
    }

    /** A nose touch registered: arm the target, jump it, and flip the banner. */
    private fun onNoseTouched() {
        stage = Stage.AWAIT_TARGET
        noseTouchedAtMs = SystemClock.elapsedRealtime()
        binding.gameView.jumpToRandomTarget()
        binding.gameView.setArmed(true)
        binding.gameView.flashNoseTouch()
        updateBanner()
    }

    private fun onTargetTapped(x: Float, y: Float) {
        if (phase != Phase.RUNNING || stage != Stage.AWAIT_TARGET) return
        val side = FingerNoseTuning.ORDER[trialIndex]
        val tx = binding.gameView.targetX
        val ty = binding.gameView.targetY
        results.add(
            TrialResult(
                index = trialIndex,
                side = side,
                targetX = tx,
                targetY = ty,
                tapX = x,
                tapY = y,
                offsetPx = hypot(x - tx, y - ty),
                reactionMs = (SystemClock.elapsedRealtime() - noseTouchedAtMs)
                    .coerceAtLeast(0L),
                noseGapNorm = lastNoseGapNorm,
            )
        )
        val stageEnd =
            FingerNoseTuning.firstTrialOf(stageIndex) + FingerNoseTuning.TAPS_PER_HAND
        when {
            trialIndex + 1 < stageEnd -> startTrial(trialIndex + 1)
            stageIndex + 1 < FingerNoseTuning.STAGES.size -> startStage(stageIndex + 1)
            else -> finishRun()
        }
    }

    private fun confirmStop() {
        if (!isInGame() || phase == Phase.RESULTS) return
        AlertDialog.Builder(this)
            .setTitle("Stop the test?")
            .setMessage("Stop now and show the results so far?")
            .setPositiveButton("Stop") { _, _ -> finishRun() }
            .setNegativeButton("Continue", null)
            .show()
    }

    private fun updateBanner() {
        val side = FingerNoseTuning.ORDER[trialIndex]
        when (stage) {
            Stage.AWAIT_NOSE -> {
                binding.bannerTitle.text = "Touch your nose"
                binding.bannerSub.text =
                    "With your ${side.possessive} index finger — then tap the target."
            }

            Stage.AWAIT_TARGET -> {
                binding.bannerTitle.text = "Now tap the target"
                binding.bannerSub.text =
                    "Same finger. Land in the middle of the circle."
            }
        }
    }

    private fun finishRun() {
        if (phase == Phase.RESULTS) return
        phase = Phase.RESULTS
        mainHandler.removeCallbacks(tickRunnable)
        stopRecording()
        stopCamera()
        closeHelpers()
        binding.testTopBar.visibility = View.GONE
        binding.banner.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.stagePanel.visibility = View.GONE
        binding.previewFrame.visibility = View.GONE
        binding.previewOverlay.clear()
        showResults()
    }

    /** Tears everything down and returns to the instruction overlay. */
    private fun cleanupToInstructions() {
        mainHandler.removeCallbacks(tickRunnable)
        releaseRecorder(deleteFile = true)
        stopCamera()
        closeHelpers()
        results.clear()
        trialIndex = 0
        stageIndex = 0
        stage = Stage.AWAIT_NOSE
        noseLatched = false
        activeMs = 0L
        lastTickAt = 0L
        backgroundPaused = false
        phase = Phase.INSTRUCTIONS
        binding.gameView.reset()
        binding.testTopBar.visibility = View.GONE
        binding.banner.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.stagePanel.visibility = View.GONE
        binding.previewFrame.visibility = View.GONE
        binding.resultsPanel.visibility = View.GONE
        binding.previewOverlay.clear()
        showInstructionOverlay()
    }

    // ------------------------------------------------------------------
    // Main-thread tick: clock, HUD, readiness
    // ------------------------------------------------------------------

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        when (phase) {
            Phase.GET_READY -> updateReadyStatus(now)

            // The clock runs across stage intros too: the recording is a
            // single take covering both hands.
            Phase.HAND_INTRO, Phase.RUNNING -> {
                if (lastTickAt != 0L && !backgroundPaused) activeMs += now - lastTickAt
                lastTickAt = now
                binding.timerText.text = formatDuration(activeMs)
                if (phase == Phase.RUNNING) updateTrackingHint(now)
            }

            else -> Unit
        }
    }

    private fun updateReadyStatus(now: Long) {
        val faceFresh = now - lastFaceAt <= FingerNoseTuning.FACE_STALE_MS
        val handFresh = now - lastHandAt <= FingerNoseTuning.HAND_STALE_MS
        binding.readyStatus.text = buildString {
            append(if (faceFresh) "Face seen ✓" else "Face: not seen")
            append("      ")
            append(if (handFresh) "Hand seen ✓" else "Hand: not seen")
        }
        binding.startButton.isEnabled = faceFresh && handFresh
        binding.skipCheckButton.visibility =
            if (now - readySince > SKIP_CHECK_AFTER_MS) View.VISIBLE else View.GONE
    }

    private fun updateTrackingHint(now: Long) {
        val faceFresh = now - lastFaceAt <= FingerNoseTuning.FACE_STALE_MS
        val handFresh = now - lastHandAt <= FingerNoseTuning.HAND_STALE_MS
        when {
            !faceFresh -> {
                binding.trackingHint.text = "Sit back so your face is in view of the tablet."
                binding.trackingHint.visibility = View.VISIBLE
            }

            !handFresh -> {
                binding.trackingHint.text =
                    "Hold your hand up in front of the tablet so the camera can see it."
                binding.trackingHint.visibility = View.VISIBLE
            }

            else -> binding.trackingHint.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------
    // Nose-touch detection (main thread; hand and face arrive separately)
    // ------------------------------------------------------------------

    private fun evaluateNoseTouch() {
        if (phase != Phase.RUNNING) return
        val now = SystemClock.elapsedRealtime()
        val handFresh = now - lastHandAt <= FingerNoseTuning.HAND_STALE_MS
        val faceFresh = now - lastFaceAt <= FingerNoseTuning.FACE_STALE_MS
        val tip = if (handFresh) activeTip() else null
        val nose = latestNose
        val eyeL = latestEyeL
        val eyeR = latestEyeR

        if (tip == null || nose == null || eyeL == null || eyeR == null || !faceFresh) {
            binding.gameView.setNoseProgress(0f)
            return
        }

        val w = analysisW.toFloat()
        val h = analysisH.toFloat()
        val interOcular = hypot((eyeL[0] - eyeR[0]) * w, (eyeL[1] - eyeR[1]) * h)
        if (interOcular < MIN_INTER_OCULAR_PX) {
            // Eyes too bunched to be a real face reading.
            binding.gameView.setNoseProgress(0f)
            return
        }
        val gapNorm = hypot((tip.tipX - nose[0]) * w, (tip.tipY - nose[1]) * h) / interOcular

        binding.gameView.setNoseProgress(progressFor(gapNorm))

        val touching = gapNorm < FingerNoseTuning.NOSE_TOUCH_FACTOR
        // Leave the hysteresis band before another touch can register.
        if (gapNorm > FingerNoseTuning.NOSE_RELEASE_FACTOR) noseLatched = false

        if (stage == Stage.AWAIT_NOSE && touching && !noseLatched) {
            noseLatched = true
            lastNoseGapNorm = gapNorm
            onNoseTouched()
        }
    }

    private fun progressFor(gapNorm: Float): Float {
        val span = FingerNoseTuning.NOSE_RELEASE_FACTOR - FingerNoseTuning.NOSE_TOUCH_FACTOR
        return ((FingerNoseTuning.NOSE_RELEASE_FACTOR - gapNorm) / span).coerceIn(0f, 1f)
    }

    /** The index fingertip of the hand the current trial asks for, else any hand. */
    private fun activeTip(): TrackedHand? {
        val needed = FingerNoseTuning.ORDER[trialIndex]
        return latestHands.firstOrNull { it.side == needed } ?: latestHands.firstOrNull()
    }

    // ------------------------------------------------------------------
    // MediaPipe callbacks (background thread — hop to main before touching views)
    // ------------------------------------------------------------------

    override fun onHandLandmarkerResults(resultBundle: HandLandmarkerHelper.ResultBundle) {
        val result = resultBundle.results.firstOrNull() ?: return
        val landmarks = result.landmarks()
        val handednesses = result.handednesses()
        val hands = ArrayList<TrackedHand>(landmarks.size)
        for (i in landmarks.indices) {
            val tip = landmarks[i].getOrNull(INDEX_TIP) ?: continue
            val side = HandSide.fromMediaPipe(
                handednesses.getOrNull(i)?.firstOrNull()?.categoryName()
            )
            hands.add(TrackedHand(side, tip.x(), tip.y()))
        }
        val w = resultBundle.inputImageWidth
        val h = resultBundle.inputImageHeight
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            latestHands = hands
            // Only an actual detection refreshes the clock; an empty result
            // (hand out of frame) must read as "not detected".
            if (hands.isNotEmpty()) lastHandAt = SystemClock.elapsedRealtime()
            analysisW = w
            analysisH = h
            binding.previewOverlay.setHandResults(
                result, h, w, RunningMode.LIVE_STREAM,
            )
            evaluateNoseTouch()
        }
    }

    override fun onPoseLandmarkerResults(resultBundle: PoseLandmarkerHelper.ResultBundle) {
        val result = resultBundle.results.firstOrNull() ?: return
        val landmarks = result.landmarks().firstOrNull() ?: return
        if (landmarks.size <= RIGHT_EYE) return
        val nose = floatArrayOf(landmarks[NOSE].x(), landmarks[NOSE].y())
        val eyeL = floatArrayOf(landmarks[LEFT_EYE].x(), landmarks[LEFT_EYE].y())
        val eyeR = floatArrayOf(landmarks[RIGHT_EYE].x(), landmarks[RIGHT_EYE].y())
        val w = resultBundle.inputImageWidth
        val h = resultBundle.inputImageHeight
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            lastFaceAt = SystemClock.elapsedRealtime()
            latestNose = nose
            latestEyeL = eyeL
            latestEyeR = eyeR
            if (analysisW <= 1) {
                analysisW = w
                analysisH = h
            }
            binding.previewOverlay.setFace(
                nose, eyeL, eyeR,
                isTouching = latestNoseGapIsTouch(),
            )
            evaluateNoseTouch()
        }
    }

    private fun latestNoseGapIsTouch(): Boolean =
        noseLatched && stage == Stage.AWAIT_TARGET

    override fun onHandLandmarkerError(error: String, errorCode: Int) {
        Log.e(TAG, "Hand landmarker error: $error")
        showTrackingError("hand")
    }

    override fun onPoseLandmarkerError(error: String, errorCode: Int) {
        Log.e(TAG, "Pose landmarker error: $error")
        showTrackingError("face")
    }

    private fun showTrackingError(what: String) {
        if (errorToastShown) return
        errorToastShown = true
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            Toast.makeText(
                this, "There was a problem tracking your $what.", Toast.LENGTH_LONG,
            ).show()
        }
    }

    // ------------------------------------------------------------------
    // Camera
    // ------------------------------------------------------------------

    private fun bindCamera(provider: ProcessCameraProvider) {
        try {
            val selector = CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
                .build()
            val rotation = binding.previewView.display?.rotation
                ?: android.view.Surface.ROTATION_0

            // Preview, video and analysis MUST agree on one aspect ratio here:
            // the landmark overlay maps normalised analysis coordinates onto
            // the preview, which is only valid if all three show the same
            // field of view. Left to itself the preview follows VideoCapture's
            // 16:9 while ImageAnalysis falls back to 4:3 (a narrower field of
            // view), and the skeleton is then drawn at the wrong scale.
            val sixteenNine = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()

            preview = Preview.Builder()
                .setResolutionSelector(sixteenNine)
                .setTargetRotation(rotation)
                .build()
                .also { it.setSurfaceProvider(binding.previewView.surfaceProvider) }

            imageAnalyzer = ImageAnalysis.Builder()
                .setResolutionSelector(sixteenNine)
                .setTargetRotation(rotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { analyzer ->
                    analyzer.setAnalyzer(analysisExecutor) { image -> analyzeFrame(image) }
                }

            val recorder = videoRecorder ?: throw IllegalStateException("No recorder prepared")
            videoCapture = VideoCapture.Builder(recorder)
                .setResolutionSelector(sixteenNine)
                .build()
            camera = provider.bindToLifecycle(
                this, selector, videoCapture, imageAnalyzer, preview,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Camera bind failed", e)
            camera = null
            stopCamera()
        }
    }

    /**
     * One camera frame, fanned out to both landmarkers from a single
     * rotated/flipped bitmap. Both helpers expose `detectAsync`, so neither
     * has to own (and close) the [ImageProxy] — this method does, once.
     *
     * Like [com.example.phl.activities.eyetrack.FaceTracker] this is
     * stride-aware: CameraX pads RGBA rows, and copying a padded buffer
     * straight into a width*height bitmap shears the image.
     */
    private fun analyzeFrame(image: ImageProxy) {
        val hand = handHelper
        val pose = poseHelper
        image.use { proxy ->
            if (hand == null && pose == null) return
            try {
                val rotation = proxy.imageInfo.rotationDegrees
                val plane = proxy.planes[0]
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val w = proxy.width
                val h = proxy.height
                val rowPadding = rowStride - pixelStride * w

                val paddedWidth = w + rowPadding / pixelStride
                val buffer = Bitmap.createBitmap(paddedWidth, h, Bitmap.Config.ARGB_8888)
                buffer.copyPixelsFromBuffer(plane.buffer)

                val cropped = if (rowPadding == 0) {
                    buffer
                } else {
                    Bitmap.createBitmap(buffer, 0, 0, w, h).also { buffer.recycle() }
                }

                val matrix = Matrix().apply {
                    postRotate(rotation.toFloat())
                    postScale(-1f, 1f, w.toFloat(), h.toFloat())
                }
                val rotated = Bitmap.createBitmap(
                    cropped, 0, 0, cropped.width, cropped.height, matrix, true,
                )
                if (cropped !== rotated) cropped.recycle()

                // The bitmap must outlive the (async) inference calls, so it is
                // intentionally not recycled here. One shared bitmap, two tasks.
                val frameTime = SystemClock.uptimeMillis()
                hand?.detectAsync(BitmapImageBuilder(rotated).build(), frameTime)
                pose?.detectAsync(BitmapImageBuilder(rotated).build(), frameTime)
            } catch (e: Exception) {
                Log.e(TAG, "Frame handling failed", e)
            }
        }
    }

    private fun startRecording() {
        val file = videoFile ?: return
        try {
            val pending = videoRecorder?.prepareRecording(
                this,
                FileOutputOptions.Builder(file).build(),
            )
            // Video only: this test has nothing to listen to.
            recording = pending?.start(analysisExecutor) { event -> onVideoEvent(event) }
        } catch (e: Exception) {
            Log.e(TAG, "Could not start video recording", e)
            recording = null
            recordingFailed = true
        }
    }

    private fun onVideoEvent(event: VideoRecordEvent) {
        if (event is VideoRecordEvent.Finalize && event.hasError()) {
            Log.e(TAG, "Recording finalized with error ${event.error}")
            recordingFailed = true
        }
    }

    private fun stopRecording() {
        val active = recording ?: return
        try {
            active.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Recording stop failed", e)
            recordingFailed = true
        }
        try {
            active.close()
        } catch (e: Exception) {
            Log.e(TAG, "Recording close failed", e)
        }
        recording = null
    }

    private fun releaseRecorder(deleteFile: Boolean) {
        stopRecording()
        if (deleteFile) videoFile?.delete()
    }

    private fun stopCamera() {
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Log.e(TAG, "Camera unbind failed", e)
        }
        camera = null
        imageAnalyzer = null
        videoCapture = null
        preview = null
    }

    /**
     * Closes both landmarkers on [analysisExecutor] — the thread they were
     * created on and the only one that runs them. Safe to call repeatedly.
     */
    private fun closeHelpers() {
        val hand = handHelper
        val pose = poseHelper
        handHelper = null
        poseHelper = null
        if (hand == null && pose == null) return
        if (analysisExecutor.isShutdown) {
            hand?.clearHandLandmarker()
            pose?.clearPoseLandmarker()
            return
        }
        try {
            analysisExecutor.submit {
                hand?.clearHandLandmarker()
                pose?.clearPoseLandmarker()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to close the models", e)
            hand?.clearHandLandmarker()
            pose?.clearPoseLandmarker()
        }
    }

    // ------------------------------------------------------------------
    // Results
    // ------------------------------------------------------------------

    private fun showResults() {
        val density = resources.displayMetrics.density
        val visibleRadiusPx = FingerNoseTuning.VISIBLE_RADIUS_DP * density
        val idealRadiusPx = FingerNoseTuning.IDEAL_RADIUS_DP * density
        val session = FingerNoseSession(results.toList(), visibleRadiusPx, idealRadiusPx)

        binding.resultsChart.setSession(session)

        binding.resultsSubtitle.text = if (session.total == 0) {
            "No trials were completed."
        } else {
            String.format(
                Locale.US,
                "You tapped %d of %d targets inside the middle circle (%.0f%%).",
                session.trials.count { it.offsetPx <= idealRadiusPx },
                session.total,
                session.onTargetFraction * 100f,
            )
        }
        binding.resultsStats.text = buildStats(session, density)

        val notes = mutableListOf<String>()
        if (session.total < FingerNoseTuning.TRIAL_COUNT) {
            notes += "The test was stopped early, after ${session.total} of " +
                "${FingerNoseTuning.TRIAL_COUNT} trials."
        }
        if (recordingFailed) {
            notes += "The recorder reported a problem, so the video may be incomplete."
        }
        binding.resultsNote.text = notes.joinToString("\n")
        binding.resultsNote.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE

        val file = videoFile
        val ok = file != null && file.exists() && file.length() > 0L
        if (ok) {
            binding.openVideoButton.isEnabled = true
        } else {
            file?.delete()
            binding.openVideoButton.isEnabled = false
        }

        // Handy for tuning the nose-touch threshold from a real session.
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "session done: trials=%d onTarget=%.0f%% meanOffset=%.1fdp " +
                    "meanReaction=%dms gapRange=%.2f..%.2f (touch<%.2f release>%.2f)",
                session.total,
                session.onTargetFraction * 100f,
                (session.meanOffsetPx ?: -1f) / density,
                session.meanReactionMs ?: -1L,
                session.minNoseGapNorm ?: -1f,
                session.maxNoseGapNorm ?: -1f,
                FingerNoseTuning.NOSE_TOUCH_FACTOR,
                FingerNoseTuning.NOSE_RELEASE_FACTOR,
            ),
        )

        binding.resultsPanel.visibility = View.VISIBLE
    }

    private fun buildStats(session: FingerNoseSession, density: Float): String {
        if (session.total == 0) return ""
        val sb = StringBuilder()
        session.meanOffsetPx?.let {
            sb.append(
                String.format(
                    Locale.US,
                    "Mean distance from centre: %.0f px (%.0f dp)",
                    it, it / density,
                )
            )
        }
        session.meanReactionMs?.let {
            sb.append(String.format(Locale.US, "    ·    mean response: %d ms", it))
        }
        sb.append('\n')

        HandSide.entries.forEach { side ->
            val count = session.trials.count { it.side == side }
            if (count == 0) return@forEach
            val offset = session.meanOffsetPxFor(side)
            val reaction = session.meanReactionMsFor(side)
            sb.append(String.format(Locale.US, "%s (%d):  ", side.label, count))
            if (offset != null) sb.append(String.format(Locale.US, "%.0f dp", offset / density))
            if (reaction != null) {
                sb.append(String.format(Locale.US, "  ·  %.0f ms", reaction.toFloat()))
            }
            sb.append('\n')
        }

        val minGap = session.minNoseGapNorm
        val maxGap = session.maxNoseGapNorm
        if (minGap != null && maxGap != null) {
            sb.append(
                String.format(
                    Locale.US,
                    "Nose-gap at touch: %.2f – %.2f eye-widths (touch below %.2f)",
                    minGap, maxGap, FingerNoseTuning.NOSE_TOUCH_FACTOR,
                )
            )
        }
        return sb.toString().trimEnd()
    }

    private fun openVideo(file: File) {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.eyetracking.files", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_TITLE, file.name)
        }
        try {
            startActivity(Intent.createChooser(intent, "Open video"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No app found to play the video.", Toast.LENGTH_LONG).show()
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms + 999L) / 1000L
        return String.format(Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    /**
     * Hides the status and navigation bars and lets the layout use the full
     * height, matching the fullscreen Unity tests.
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
        private const val TAG = "FingerNoseTest"

        /** Two hands, so the tracker can still pick the right one if both appear. */
        private const val MAX_HANDS = 2

        /** MediaPipe hand-landmark index of the index fingertip. */
        private const val INDEX_TIP = 8

        // MediaPipe pose-landmark indices for the face marks we use.
        private const val NOSE = 0
        private const val LEFT_EYE = 2
        private const val RIGHT_EYE = 5

        /** Below this the eye landmarks are too bunched to scale by. */
        private const val MIN_INTER_OCULAR_PX = 6f

        /** How long the get-ready screen waits before offering to skip the check. */
        private const val SKIP_CHECK_AFTER_MS = 10_000L
    }
}
