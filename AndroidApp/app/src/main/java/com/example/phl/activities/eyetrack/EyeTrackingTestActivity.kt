package com.example.phl.activities.eyetrack

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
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
import androidx.camera.video.FileOutputOptions

import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.platform.ComposeView
import com.example.phl.R
import com.example.phl.data.AppDatabase
import com.example.phl.data.video.FaceLog
import com.example.phl.data.video.VideoSessionMetadata
import com.example.phl.data.video.VideoSessionRecord
import com.example.phl.databinding.ActivityEyeTrackingTestBinding
import com.example.phl.sync.VideoSyncScheduler
import com.example.phl.utils.PermissionManager
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.text.SimpleDateFormat
import com.google.common.util.concurrent.ListenableFuture
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/**
 * Eye Tracking Test.
 *
 * A dot moves across the screen along a fixed, user-selected pattern
 * ([EyeTrackingPattern]) while the user is asked to follow it with their eyes.
 *
 * The front camera runs in the background (no full-screen preview):
 *  - the app's existing MediaPipe pose pipeline (via [FaceTracker], the same
 *    one the other games use through MediaPipeService) checks that the
 *    user's face is in frame; the test waits for a face before it starts, and
 *    while the face is out of frame both the target and the video recording
 *    pause,
 *  - a CameraX VideoCapture + Recorder records the user to an MP4 file (plus
 *    a small CSV sidecar logging face presence, aligned to the video
 *    timeline),
 *  - a small CameraX [Preview] in the bottom-right corner (debug aid only)
 *    lets the user see what the camera sees.
 *
 * Videos are saved to `getExternalFilesDir(null)/eye_tracking/`. When a run
 * finishes with a valid recording, a [VideoSessionRecord] is saved and the
 * video + sidecar are queued for upload to the score server's media store
 * (see [VideoSyncWorker]) so the clinician can review them; the local copies
 * are kept.
 */
class EyeTrackingTestActivity : AppCompatActivity() {

    private enum class Phase { INSTRUCTIONS, WAITING_FACE, RUNNING, RESULTS }

    private lateinit var binding: ActivityEyeTrackingTestBinding

    // Pre-game instruction overlay (same system as the Unity games): a
    // ComposeView added on top of the activity content, dismissed when the
    // user taps "Let's Begin!".
    private var instructionOverlayView: ComposeView? = null

    private var phase = Phase.INSTRUCTIONS
    private var selectedPattern = EyeTrackingPattern.CIRCLE
    private var durationMs = DEFAULT_DURATION_MS

    // Camera / recording
    private lateinit var cameraProviderFuture: ListenableFuture<ProcessCameraProvider>
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageAnalyzer: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var preview: Preview? = null
    private var videoRecorder: Recorder? = null
    private var recording: Recording? = null
    private var recordingFailed = false
    private var videoFile: File? = null
    private var faceLogFile: File? = null

    // Per-run sync identity (media store, see [VideoSyncWorker]): the device
    // mints the sessionId; start/end are epoch millis, UTC.
    private var runSessionId: String? = null
    private var runStartEpochMs = 0L
    private var runEndEpochMs = 0L

    // Face tracking
    private var faceTracker: FaceTracker? = null
    private val faceExecutor = Executors.newSingleThreadExecutor()
    private var faceVisible = false
    private var lastFaceSeenAt = 0L
    private var faceLostSince = 0L

    // Face presence sidecar log (executor thread only)
    @Volatile
    private var faceLogWriter: BufferedWriter? = null
    private val faceLogExecutor = Executors.newSingleThreadExecutor()

    // Test bookkeeping
    private var pausedMs = 0L
    private var backgroundPaused = false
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
        binding = ActivityEyeTrackingTestBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideStatusBar()
        // The tracking screen uses the app's baseline teal (same as the
        // game list); a white dot stands out on it. The instructions-page
        // preview stays on black.
        binding.eyeTrackingView.setBackgroundColor(Color.parseColor("#FF20A086"))
        binding.eyeTrackingView.targetColor = Color.WHITE
        cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        showInstructionOverlay()

        binding.openVideoButton.setOnClickListener { videoFile?.let { openVideo(it) } }
        binding.backButton.setOnClickListener { finish() }
    }

    /** Adds the instruction overlay on top of the test content. */
    private fun showInstructionOverlay() {
        // The game view stays visible behind the overlay: its teal
        // background makes the 50%-black left panel read as a 50%-darker
        // teal, but the idle guide is hidden so it does not ghost behind
        // the preview's own line.
        binding.eyeTrackingView.guideAlpha = 0f
        val overlay = ComposeView(this).apply {
            setContent {
                EyeTrackingInstructionOverlay(
                    onBack = { finish() },
                    onBegin = { pattern, ms ->
                        selectedPattern = pattern
                        durationMs = ms
                        instructionOverlayView?.visibility = View.GONE
                        binding.eyeTrackingView.guideAlpha =
                            EyeTrackingView.DEFAULT_GUIDE_ALPHA
                        startTest()
                    }
                )
            }
        }
        instructionOverlayView = overlay
        findViewById<ViewGroup>(android.R.id.content).addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    override fun onResume() {
        super.onResume()
        // The system can restore the bars when we return from the background.
        hideStatusBar()
        // If the camera permission was revoked while we were away, the test
        // cannot continue: tear it down and go back to the instructions.
        if (phase == Phase.WAITING_FACE || phase == Phase.RUNNING) {
            if (!PermissionManager.checkAndRequestCameraPermission(this)) {
                Toast.makeText(
                    this,
                    "Camera permission is required for the eye tracking test.",
                    Toast.LENGTH_LONG
                ).show()
                cleanupToInstructions()
                return
            }
            // Restart the face-check tick (removed in onPause).
            mainHandler.removeCallbacks(tickRunnable)
            if (backgroundPaused) {
                // Don't let the pre-background face timestamp cause an
                // immediate false "face lost" pause once frames resume.
                backgroundPaused = false
                lastFaceSeenAt = SystemClock.elapsedRealtime()
            }
            mainHandler.postDelayed(tickRunnable, TICK_MS)
        }
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(tickRunnable)
        // The camera unbinds in the background: pause the target and the
        // recording together so the video timeline stays aligned with the
        // test timeline (the target resumes via tick() when the face is
        // seen again after onResume).
        if (phase == Phase.RUNNING && !binding.eyeTrackingView.isPaused) {
            backgroundPaused = true
            binding.eyeTrackingView.pause()
            recording?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(tickRunnable)
        stopRecording()
        stopCamera()
        closeFaceTracker()
        stopFaceLog()
        faceExecutor.shutdown()
        faceLogExecutor.shutdown()
    }

    /**
     * Closes the landmarker on faceExecutor — the thread it was created on and
     * the only one that runs it. Safe to call more than once (and before the
     * tracker exists).
     */
    private fun closeFaceTracker() {
        val tracker = faceTracker ?: return
        if (faceExecutor.isShutdown) {
            tracker.close()
            return
        }
        try {
            faceExecutor.submit { tracker.close() }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to close the pose model", e)
            tracker.close()
        }
    }

    @Suppress("MissingSuperCall")
    override fun onBackPressed() {
        when (phase) {
            Phase.WAITING_FACE, Phase.RUNNING -> AlertDialog.Builder(this)
                .setTitle("Stop test?")
                .setMessage("The test is in progress. Stop it and discard the video?")
                .setPositiveButton("Stop") { _, _ -> cleanupToInstructions() }
                .setNegativeButton("Continue", null)
                .show()
            else -> super.onBackPressed()
        }
    }

    // ------------------------------------------------------------------
    // Test lifecycle
    // ------------------------------------------------------------------

    private fun startTest() {
        if (!PermissionManager.checkAndRequestCameraPermission(this)) {
            Toast.makeText(
                this,
                "Camera permission is needed for the eye tracking test.",
                Toast.LENGTH_LONG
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

        if (faceTracker == null) faceTracker = FaceTracker(this)
        val tracker = faceTracker!!
        // Create the landmarker on faceExecutor, the same thread the analyzer
        // runs on: PoseLandmarkerHelper requires the landmarker to be built on
        // the thread that uses it (mandatory for the GPU delegate, and the CPU
        // landmarker is not safe to hand across threads either). Building it on
        // the main thread here made detection unreliable.
        val createdOk = try {
            faceExecutor.submit<Boolean> { tracker.isReady || tracker.create() }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Pose model initialisation failed", e)
            false
        }
        if (!createdOk) {
            Log.e(TAG, "Pose model failed to load")
            Toast.makeText(
                this,
                "The pose model could not be loaded, so the test cannot verify your face is in frame.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val storageRoot = getExternalFilesDir(null)
        if (storageRoot == null) {
            Toast.makeText(this, "Storage is not available.", Toast.LENGTH_LONG).show()
            return
        }
        val dir = File(storageRoot, "eye_tracking").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName =
            "EyeTracking_${selectedPattern.name.lowercase(Locale.US)}_${durationMs / 1000}s_$stamp"
        videoFile = File(dir, "$baseName.mp4")
        faceLogFile = File(dir, "$baseName.face.csv")
        runSessionId = UUID.randomUUID().toString()
        runStartEpochMs = 0L
        runEndEpochMs = 0L

        videoRecorder = Recorder.Builder()
            .setTargetVideoEncodingBitRate(VIDEO_BIT_RATE_BPS)
            .build()

        bindCamera(provider)
        if (camera == null) {
            releaseRecorder(deleteFile = true)
            Toast.makeText(this, "Could not open the front camera.", Toast.LENGTH_LONG).show()
            return
        }

        faceVisible = false
        lastFaceSeenAt = 0L
        faceLostSince = 0L
        pausedMs = 0L
        phase = Phase.WAITING_FACE
        instructionOverlayView?.visibility = View.GONE
        binding.waitOverlay.visibility = View.VISIBLE
        binding.debugPreviewFrame.visibility = View.VISIBLE
        mainHandler.postDelayed(tickRunnable, TICK_MS)
    }

    /**
     * Binds the front camera with three use cases: video capture via the
     * [Recorder] (not yet started), image analysis for the face check, and
     * a small corner [Preview] for debugging (same setup as the ball test's
     * CameraFragment).
     */
    private fun bindCamera(provider: ProcessCameraProvider) {
        try {
            val selector = CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
                .build()

            // Only using the 4:3 ratio because it is the closest to our models
            // (same choice as the ball test's CameraFragment).
            preview = Preview.Builder()
                .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                .setTargetRotation(binding.debugPreview.display.rotation)
                .build()
                .also { it.setSurfaceProvider(binding.debugPreview.surfaceProvider) }

            imageAnalyzer = ImageAnalysis.Builder()
                .setTargetResolution(Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT))
                // Kept for parity with the ball test's CameraFragment. Note this
                // is NOT what fixed the stalled "Looking for your face" state:
                // the activity is landscape-locked, so display.rotation is
                // ROTATION_0 and this is a no-op here. The real bug was
                // FaceTracker ignoring the camera buffer's row stride.
                .setTargetRotation(binding.debugPreview.display.rotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also {
                    it.setAnalyzer(faceExecutor) { image ->
                        val tracker = faceTracker
                        if (tracker == null) {
                            image.close()
                        } else {
                            tracker.analyze(image) { present ->
                                if (present) {
                                    mainHandler.post {
                                        lastFaceSeenAt = SystemClock.elapsedRealtime()
                                    }
                                }
                            }
                        }
                    }
                }

            val recorder = videoRecorder ?: throw IllegalStateException("No recorder prepared")
            videoCapture = VideoCapture.withOutput(recorder)
            camera =
                provider.bindToLifecycle(this, selector, videoCapture, imageAnalyzer, preview)
        } catch (e: Exception) {
            Log.e(TAG, "Camera bind failed", e)
            camera = null
            stopCamera()
        }
    }

    /** Called once the face check confirms the face is in frame. */
    private fun beginRun() {
        phase = Phase.RUNNING
        runStartEpochMs = System.currentTimeMillis()
        binding.waitOverlay.visibility = View.GONE
        binding.testTopBar.visibility = View.VISIBLE
        showFaceChip(faceVisible)

        try {
            val file = videoFile
            if (file != null) {
                val pending = videoRecorder?.prepareRecording(
                    this,
                    FileOutputOptions.Builder(file).build()
                )
                recording = pending?.start(faceExecutor) { _ -> }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not start video recording", e)
            recording = null
            recordingFailed = true
        }
        startFaceLog(faceLogFile)

        binding.eyeTrackingView.onFinished = { onTestFinished() }
        binding.eyeTrackingView.pattern = selectedPattern
        binding.eyeTrackingView.start(durationMs)
    }

    private fun onTestFinished() {
        if (phase != Phase.RUNNING) return
        phase = Phase.RESULTS
        mainHandler.removeCallbacks(tickRunnable)
        stopRecording()
        stopCamera()
        closeFaceTracker()
        stopFaceLog()
        runEndEpochMs = System.currentTimeMillis()
        binding.debugPreviewFrame.visibility = View.GONE
        showResults()
        recordAndQueueVideoSync()
    }

    /**
     * Saves a [VideoSessionRecord] for the finished run and queues the video
     * (+ face sidecar) for upload. Runs on a background thread: the face-CSV
     * read and Room insert must not block the results panel. Local files are
     * kept after sync — the server is a replica, not the source of truth.
     */
    private fun recordAndQueueVideoSync() {
        val video = videoFile ?: return
        val sessionId = runSessionId ?: return
        val startMs = runStartEpochMs
        val endMs = runEndEpochMs.coerceAtLeast(startMs)
        val pausedMs = this.pausedMs
        val pattern = selectedPattern
        val duration = durationMs
        if (!video.exists() || video.length() <= 0L) return
        val faceLog = faceLogFile
        val logExecutor = faceLogExecutor
        Thread {
            try {
                // The face log's final writes/close run on faceLogExecutor
                // (single-threaded, FIFO): park a barrier task so the last
                // sample is flushed before we read the file.
                try {
                    logExecutor.submit { }.get(FACE_LOG_BARRIER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    Log.w(TAG, "Face log barrier timed out; stats may miss the final samples")
                }
                val stats = FaceLog.readStats(faceLog)
                val metadata = VideoSessionMetadata.json(
                    testType = TEST_TYPE,
                    videoFileName = video.name,
                    videoSizeBytes = video.length(),
                    startTime = startMs,
                    pattern = pattern.name.lowercase(Locale.US),
                    plannedDurationSeconds = duration / 1000,
                    durationSeconds = (stats?.totalSeconds ?: (duration / 1000.0)).toLong(),
                    pausedSeconds = pausedMs / 1000,
                    face = stats,
                )
                runBlocking {
                    AppDatabase.getInstance(applicationContext).videoSessionDao().insert(
                        VideoSessionRecord(
                            sessionId = sessionId,
                            testType = TEST_TYPE,
                            videoPath = video.absolutePath,
                            faceLogPath = faceLog?.absolutePath,
                            fileSizeBytes = video.length(),
                            startTime = startMs,
                            endTime = endMs,
                            metadataJson = metadata,
                        )
                    )
                }
                VideoSyncScheduler.triggerAfterTest(applicationContext)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to queue video sync", e)
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Face check + test clock (main thread, every TICK_MS)
    // ------------------------------------------------------------------

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val visible = now - lastFaceSeenAt < FACE_DEBOUNCE_MS
        if (visible != faceVisible) {
            faceVisible = visible
            if (phase == Phase.RUNNING) showFaceChip(visible)
        }
        when (phase) {
            Phase.WAITING_FACE -> {
                if (faceVisible) beginRun()
            }

            Phase.RUNNING -> {
                if (faceVisible) {
                    faceLostSince = 0L
                    if (binding.eyeTrackingView.isPaused) {
                        binding.eyeTrackingView.resume()
                        recording?.resume()
                        showFaceChip(true)
                    }
                } else {
                    if (faceLostSince == 0L) {
                        faceLostSince = now
                    } else if (now - faceLostSince >= FACE_LOSS_PAUSE_MS &&
                        !binding.eyeTrackingView.isPaused
                    ) {
                        binding.eyeTrackingView.pause()
                        recording?.pause()
                        showFaceChip(false)
                    }
                }
                if (binding.eyeTrackingView.isPaused) pausedMs += TICK_MS
                binding.timerText.text =
                    formatRemaining((durationMs - binding.eyeTrackingView.elapsedMs).coerceAtLeast(0L))
                // The view clock only advances while the target moves, which
                // matches the video timeline (the recording pauses with it),
                // so both stay aligned.
                if (recording != null) {
                    logFaceSample(binding.eyeTrackingView.elapsedMs, faceVisible)
                }
            }

            else -> Unit
        }
    }

    private fun showFaceChip(visible: Boolean) {
        binding.faceChip.text =
            if (visible) "Face found" else "Face not found — look at the screen"
        binding.faceChip.setBackgroundColor(
            if (visible) Color.argb(160, 0, 130, 60) else Color.argb(160, 170, 30, 30)
        )
        binding.faceChip.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------
    // Recording + face log
    // ------------------------------------------------------------------

    private fun startFaceLog(file: File?) {
        val logFile = file ?: return
        faceLogExecutor.execute {
            try {
                val writer = BufferedWriter(FileWriter(logFile))
                writer.write("elapsed_ms,face_present")
                writer.newLine()
                writer.flush()
                faceLogWriter = writer
            } catch (e: IOException) {
                Log.e(TAG, "Could not open face log", e)
            }
        }
    }

    private fun logFaceSample(elapsedMs: Long, present: Boolean) {
        val writer = faceLogWriter ?: return
        faceLogExecutor.execute {
            try {
                writer.write("$elapsedMs,$present")
                writer.newLine()
                writer.flush()
            } catch (e: IOException) {
                Log.e(TAG, "Face log write failed", e)
            }
        }
    }

    private fun stopFaceLog() {
        val writer = faceLogWriter ?: return
        faceLogWriter = null
        faceLogExecutor.execute {
            try {
                writer.close()
            } catch (e: IOException) {
                Log.e(TAG, "Face log close failed", e)
            }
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
        if (deleteFile) {
            videoFile?.delete()
            faceLogFile?.delete()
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
        videoCapture = null
        preview = null
    }

    /** Tears everything down and returns to the instruction panel. */
    private fun cleanupToInstructions() {
        mainHandler.removeCallbacks(tickRunnable)
        releaseRecorder(deleteFile = true)
        stopCamera()
        closeFaceTracker()
        stopFaceLog()
        binding.eyeTrackingView.reset()
        faceVisible = false
        lastFaceSeenAt = 0L
        faceLostSince = 0L
        pausedMs = 0L
        phase = Phase.INSTRUCTIONS
        binding.testTopBar.visibility = View.GONE
        binding.faceChip.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.debugPreviewFrame.visibility = View.GONE
        binding.resultsPanel.visibility = View.GONE
        showInstructionOverlay()
    }

    // ------------------------------------------------------------------
    // Results
    // ------------------------------------------------------------------

    private fun showResults() {
        binding.testTopBar.visibility = View.GONE
        binding.faceChip.visibility = View.GONE

        val file = videoFile
        val ok = !recordingFailed && file != null && file.exists() && file.length() > 0L
        if (!ok) {
            file?.delete()
            faceLogFile?.delete()
        }
        if (ok) {
            binding.videoFileText.text = file?.absolutePath
            binding.openVideoButton.isEnabled = true
        } else {
            binding.videoFileText.text = "No video was saved (recording failed)."
            binding.openVideoButton.isEnabled = false
        }
        if (pausedMs > 500L) {
            binding.pausedNoteText.text =
                "The target (and the video) paused for about ${pausedMs / 1000}s while your face was out of frame."
            binding.pausedNoteText.visibility = View.VISIBLE
        } else {
            binding.pausedNoteText.visibility = View.GONE
        }

        val summary = facePresenceSummary(faceLogFile)
        if (summary != null) {
            binding.faceSummaryText.text = summary
            binding.faceSummaryText.visibility = View.VISIBLE
        } else {
            binding.faceSummaryText.visibility = View.GONE
        }

        binding.resultsPanel.visibility = View.VISIBLE
    }

    /**
     * Reads the face-presence sidecar and summarizes how much of the
     * (active) test the face was in frame. The CSV only contains samples
     * from while the target was moving, so the denominator is the active
     * time.
     */
    private fun facePresenceSummary(logFile: File?): String? =
        FaceLog.summary(logFile, "active test time")

    private fun openVideo(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.eyetracking.files", file)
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

    private fun formatRemaining(ms: Long): String {
        val totalSeconds = (ms + 999L) / 1000L
        return String.format(Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    /**
     * Hides the status and navigation bars and lets the layout use the full
     * height, matching the fullscreen Unity tests (whose system bars never
     * show). A swipe from the edge brings a bar back transiently.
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
        private const val TAG = "EyeTrackingTest"
        private const val TEST_TYPE = "EyeTracking"
        private const val DEFAULT_DURATION_MS = 30_000L
        // 4 Mbps is a compromise: the recording exists for the clinician to
        // watch eye movement and the face, and it is uploaded whole to the
        // score server, so half the old 8 Mbps keeps a 30 s run near 15 MB.
        private const val VIDEO_BIT_RATE_BPS = 4_000_000
        private const val FACE_LOG_BARRIER_TIMEOUT_MS = 2_000L
        // Small analysis frames are enough for a face-presence check.
        private const val ANALYSIS_WIDTH = 480
        private const val ANALYSIS_HEIGHT = 640
        // How long without a detection before we consider the face gone.
        private const val FACE_DEBOUNCE_MS = 800L
        // How long the face can be gone before the test pauses.
        private const val FACE_LOSS_PAUSE_MS = 1200L
        private const val TICK_MS = 200L
    }
}
