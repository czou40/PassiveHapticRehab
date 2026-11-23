package com.example.phl.activities.eyetrack

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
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
import com.example.phl.databinding.ActivityReadingTestBinding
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
 * Reading Test — the [EyeTrackingTestActivity] stimulus turned into a
 * read-back task.
 *
 * A page of text ([ReadingTestText]) is shown and the user reads it aloud
 * while the front camera records them. The camera setup, face check and
 * face-presence sidecar are the same as the eye tracking test (and are
 * deliberately duplicated rather than shared: the two activities diverge in
 * the parts that matter — the stimulus, when the run ends, and what happens
 * when the face is lost — and a shared base class would be mostly hooks).
 *
 * What is different:
 *  - The recording carries the microphone, so the clinician reviewing it
 *    hears the read-back at the same time as they watch the eyes. The audio
 *    permission is therefore required up front, not optional.
 *  - There is no fixed duration. The user taps "Done reading" when they
 *    finish (with [MAX_READING_MS] as a safety cap): stopping mid-sentence
 *    would throw away the end of the passage, which is often where the
 *    interesting eye movements are.
 *  - Losing the face does NOT pause the recording, unlike the moving-target
 *    test where the target waits. The user keeps reading aloud either way, so
 *    pausing would tear a hole in the audio track and lose the words the
 *    video exists to capture. Instead the face-presence log records when the
 *    face was actually in frame and the results page summarizes it.
 *  - Going to the background does pause the recording (the camera is unbound
 *    there), together with the clock, so the video and the sidecar stay
 *    aligned.
 *
 * Recordings are saved to `getExternalFilesDir(null)/reading_test/`, next to
 * (but not mixed in with) the moving-target videos. When a run finishes with
 * a valid recording, a [VideoSessionRecord] is saved and the recording is
 * queued for upload to the score server's media store (see
 * [com.example.phl.sync.VideoSyncWorker]) so the clinician can review the
 * read-back; the local copies are kept.
 */
class ReadingTestActivity : AppCompatActivity() {

    private enum class Phase { INSTRUCTIONS, WAITING_FACE, RUNNING, RESULTS }

    private lateinit var binding: ActivityReadingTestBinding

    // Pre-game instruction overlay (same system as the Unity games): a
    // ComposeView added on top of the activity content, dismissed when the
    // user taps "Let's Begin!".
    private var instructionOverlayView: ComposeView? = null

    private var phase = Phase.INSTRUCTIONS

    // Camera / recording
    private lateinit var cameraProviderFuture: ListenableFuture<ProcessCameraProvider>
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageAnalyzer: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var preview: Preview? = null
    private var videoRecorder: Recorder? = null
    private var recording: Recording? = null

    // Written from the recording callback (faceExecutor), read on the main
    // thread when the results page is built.
    @Volatile
    private var recordingFailed = false
    private var videoFile: File? = null
    private var faceLogFile: File? = null

    // Per-run sync identity (media store, see [com.example.phl.sync.VideoSyncWorker]):
    // the device mints the sessionId; start/end are epoch millis, UTC.
    private var runSessionId: String? = null
    private var runStartEpochMs = 0L
    private var runEndEpochMs = 0L

    // Face tracking
    private var faceTracker: FaceTracker? = null
    private val faceExecutor = Executors.newSingleThreadExecutor()
    private var faceVisible = false
    private var lastFaceSeenAt = 0L

    // Face presence sidecar log (faceLogExecutor thread only)
    @Volatile
    private var faceLogWriter: BufferedWriter? = null
    private val faceLogExecutor = Executors.newSingleThreadExecutor()

    // Test bookkeeping. [activeMs] is the reading clock and matches the video
    // timeline: it advances only while phase is RUNNING and the recording is
    // not paused, so a background trip freezes both together.
    private var activeMs = 0L
    private var lastTickAt = 0L
    private var backgroundPaused = false
    private var backgroundSince = 0L
    private var backgroundMs = 0L
    private var hitTimeLimit = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            tick()
            // tick() can end the run (the safety cap), which removes this
            // callback; only keep the loop going while a run is live.
            if (phase == Phase.WAITING_FACE || phase == Phase.RUNNING) {
                mainHandler.postDelayed(this, TICK_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReadingTestBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideStatusBar()
        // The page itself is drawn by ReadingTestView: black on white, the
        // standard reading pairing, and easy to watch in the recording.
        // (The instructions-page preview — inverted, on the dark panel —
        // lives in ReadingInstructionOverlay.)
        binding.readingTestView.lines = ReadingTestText.LINES
        binding.readingTestView.textColor = READING_TEXT_COLOR
        cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        showInstructionOverlay()

        binding.doneButton.setOnClickListener { endReading(reachedTimeLimit = false) }
        binding.openVideoButton.setOnClickListener { videoFile?.let { openVideo(it) } }
        binding.backButton.setOnClickListener { finish() }
    }

    /** Adds the instruction overlay on top of the test content. */
    private fun showInstructionOverlay() {
        val overlay = ComposeView(this).apply {
            setContent {
                ReadingInstructionOverlay(
                    onBack = { finish() },
                    onBegin = {
                        instructionOverlayView?.visibility = View.GONE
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
        if (phase != Phase.WAITING_FACE && phase != Phase.RUNNING) return
        // If the camera or microphone permission was revoked while we were
        // away, the test cannot continue: tear it down and go back to the
        // instructions.
        if (!hasCameraPermission() || !hasAudioPermission()) {
            Toast.makeText(
                this,
                "Camera and microphone access are required for the reading test.",
                Toast.LENGTH_LONG
            ).show()
            cleanupToInstructions()
            return
        }
        // Restart the face-check tick (removed in onPause).
        mainHandler.removeCallbacks(tickRunnable)
        if (backgroundPaused) {
            // Don't let the pre-background face timestamp cause an immediate
            // false "face lost" once frames resume.
            lastFaceSeenAt = SystemClock.elapsedRealtime()
        }
        mainHandler.postDelayed(tickRunnable, TICK_MS)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(tickRunnable)
        // The camera unbinds in the background, so pause the recording and the
        // reading clock together; tick() resumes both once the face is back
        // in frame, which also keeps the face log aligned to the video.
        if (phase == Phase.RUNNING && !backgroundPaused) {
            backgroundPaused = true
            backgroundSince = SystemClock.elapsedRealtime()
            lastTickAt = 0L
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
                .setMessage("The test is in progress. Stop it and discard the recording?")
                .setPositiveButton("Stop") { _, _ -> cleanupToInstructions() }
                .setNegativeButton("Continue", null)
                .show()
            else -> super.onBackPressed()
        }
    }

    // ------------------------------------------------------------------
    // Permissions
    // ------------------------------------------------------------------

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------
    // Test lifecycle
    // ------------------------------------------------------------------

    private fun startTest() {
        if (!PermissionManager.checkAndRequestCameraPermission(this)) {
            Toast.makeText(
                this,
                "Camera permission is needed for the reading test.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        // Unlike the moving-target test, audio is not optional here: the whole
        // point is that the read-back is on the recording.
        if (!hasAudioPermission()) {
            PermissionManager.checkAndRequestRecordAudioPermission(this)
            Toast.makeText(
                this,
                "Microphone permission is needed to record your reading. Tap “Let’s Begin!” again afterwards.",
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
        // runs on (see the eye tracking test for why).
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
        val dir = File(storageRoot, "reading_test").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = "ReadingTest_$stamp"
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
        activeMs = 0L
        lastTickAt = 0L
        backgroundPaused = false
        backgroundMs = 0L
        hitTimeLimit = false
        recordingFailed = false
        phase = Phase.WAITING_FACE
        instructionOverlayView?.visibility = View.GONE
        binding.waitOverlay.visibility = View.VISIBLE
        binding.debugPreviewFrame.visibility = View.VISIBLE
        mainHandler.postDelayed(tickRunnable, TICK_MS)
    }

    /**
     * Binds the front camera with three use cases: video capture via the
     * [Recorder] (not yet started), image analysis for the face check, and
     * a small corner [Preview] so the user can line themselves up while the
     * test waits for a face (it is hidden during the reading itself, so it
     * cannot cover the text).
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
        // The page needs the whole screen; the preview would sit on top of it.
        binding.debugPreviewFrame.visibility = View.GONE
        binding.testTopBar.visibility = View.VISIBLE
        binding.doneBar.visibility = View.VISIBLE
        binding.readingTestView.visibility = View.VISIBLE
        showFaceChip(true)
        binding.timerText.text = formatDuration(0L)

        activeMs = 0L
        lastTickAt = SystemClock.elapsedRealtime()
        startRecording()
        startFaceLog(faceLogFile)
    }

    /**
     * Starts the video with the microphone enabled. The read-back is as much
     * a part of the recording as the eye movements, so this requests audio
     * rather than recording a silent video (the caller has already made sure
     * the permission is granted, or [withAudioEnabled] throws).
     */
    private fun startRecording() {
        val file = videoFile ?: return
        try {
            val pending = videoRecorder?.prepareRecording(
                this,
                FileOutputOptions.Builder(file).build()
            )
            recording = pending
                ?.withAudioEnabled()
                ?.start(faceExecutor) { event -> onVideoEvent(event) }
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

    /** Ends the run on "Done reading", or when [MAX_READING_MS] is reached. */
    private fun endReading(reachedTimeLimit: Boolean) {
        if (phase != Phase.RUNNING) return
        hitTimeLimit = reachedTimeLimit
        phase = Phase.RESULTS
        mainHandler.removeCallbacks(tickRunnable)
        stopRecording()
        stopCamera()
        closeFaceTracker()
        stopFaceLog()
        runEndEpochMs = System.currentTimeMillis()
        binding.testTopBar.visibility = View.GONE
        binding.doneBar.visibility = View.GONE
        binding.faceChip.visibility = View.GONE
        binding.debugPreviewFrame.visibility = View.GONE
        binding.readingTestView.visibility = View.INVISIBLE
        showResults()
        recordAndQueueVideoSync()
    }

    /**
     * Saves a [VideoSessionRecord] for the finished run and queues the
     * recording (+ face sidecar) for upload. Runs on a background thread:
     * the face-CSV read and Room insert must not block the results panel.
     * Local files are kept after sync — the server is a replica, not the
     * source of truth.
     */
    private fun recordAndQueueVideoSync() {
        val video = videoFile ?: return
        val sessionId = runSessionId ?: return
        val startMs = runStartEpochMs
        val endMs = runEndEpochMs.coerceAtLeast(startMs)
        val activeMs = this.activeMs
        val backgroundMs = this.backgroundMs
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
                    durationSeconds = activeMs / 1000,
                    pausedSeconds = backgroundMs / 1000,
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
    // Face check + reading clock (main thread, every TICK_MS)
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
                if (backgroundPaused) {
                    // The app was away: the camera was unbound, so there was
                    // nothing to record. Resume once frames are flowing again
                    // (onResume refreshed the face timestamp to avoid a false
                    // "face lost" while the camera warms up). The user may
                    // have kept reading meanwhile — the face log shows the
                    // gap, and the video timeline skips it.
                    if (faceVisible) {
                        backgroundMs += now - backgroundSince
                        backgroundPaused = false
                        lastTickAt = now
                        recording?.resume()
                        showFaceChip(true)
                    }
                } else {
                    if (lastTickAt != 0L) activeMs += now - lastTickAt
                    lastTickAt = now
                    binding.timerText.text = formatDuration(activeMs)
                    if (recording != null) logFaceSample(activeMs, faceVisible)
                    if (activeMs >= MAX_READING_MS) {
                        endReading(reachedTimeLimit = true)
                        return
                    }
                }
            }

            else -> Unit
        }
    }

    private fun showFaceChip(visible: Boolean) {
        binding.faceChip.text =
            if (visible) "Face found" else "Face not found — look at the screen"
        binding.faceChip.setBackgroundColor(
            if (visible) Color.argb(200, 0, 130, 60) else Color.argb(200, 170, 30, 30)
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
        faceVisible = false
        lastFaceSeenAt = 0L
        activeMs = 0L
        lastTickAt = 0L
        backgroundPaused = false
        backgroundMs = 0L
        hitTimeLimit = false
        phase = Phase.INSTRUCTIONS
        binding.testTopBar.visibility = View.GONE
        binding.doneBar.visibility = View.GONE
        binding.faceChip.visibility = View.GONE
        binding.waitOverlay.visibility = View.GONE
        binding.debugPreviewFrame.visibility = View.GONE
        binding.resultsPanel.visibility = View.GONE
        showInstructionOverlay()
        binding.readingTestView.visibility = View.INVISIBLE
    }

    // ------------------------------------------------------------------
    // Results
    // ------------------------------------------------------------------

    private fun showResults() {
        // Keep whatever the recorder produced even if it reported a problem:
        // video without sound still shows the eye movements. Only a missing
        // or empty file is worthless (that is what a failed start leaves).
        val file = videoFile
        val ok = file != null && file.exists() && file.length() > 0L
        if (ok) {
            binding.videoFileText.text = file?.absolutePath
            binding.openVideoButton.isEnabled = true
        } else {
            file?.delete()
            faceLogFile?.delete()
            binding.videoFileText.text = "No recording was saved (recording failed)."
            binding.openVideoButton.isEnabled = false
        }

        binding.readTimeText.text = "Reading time: ${formatDuration(activeMs)}"

        val notes = mutableListOf<String>()
        if (recordingFailed) {
            notes += "The recorder reported a problem, so the recording may be incomplete or missing sound."
        }
        if (hitTimeLimit) {
            notes += "The reading was stopped at the ${MAX_READING_MS / 60_000} minute limit."
        }
        if (backgroundMs > 500L) {
            notes += "The recording paused for about ${backgroundMs / 1000}s while the app was in the background."
        }
        val summary = facePresenceSummary(faceLogFile)
        if (summary != null) notes += summary
        if (notes.isEmpty()) {
            binding.faceSummaryText.visibility = View.GONE
        } else {
            binding.faceSummaryText.text = notes.joinToString("\n")
            binding.faceSummaryText.visibility = View.VISIBLE
        }

        binding.resultsPanel.visibility = View.VISIBLE
    }

    /**
     * Reads the face-presence sidecar and summarizes how much of the
     * (active) reading the face was in frame. The CSV only contains samples
     * from while the recording was running, so the denominator is the
     * recording's own timeline.
     */
    private fun facePresenceSummary(logFile: File?): String? =
        FaceLog.summary(logFile, "reading time")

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

    private fun formatDuration(ms: Long): String {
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
        private const val TAG = "ReadingTest"
        private const val TEST_TYPE = "ReadingTest"
        // 4 Mbps: the recording (video + speech) is uploaded whole to the
        // score server, so halving the old 8 Mbps caps a 5-minute run at
        // ~150 MB instead of ~300 MB.
        private const val VIDEO_BIT_RATE_BPS = 4_000_000
        private const val FACE_LOG_BARRIER_TIMEOUT_MS = 2_000L
        // Safety cap only: the run normally ends on "Done reading".
        private const val MAX_READING_MS = 5 * 60_000L
        // Small analysis frames are enough for a face-presence check.
        private const val ANALYSIS_WIDTH = 480
        private const val ANALYSIS_HEIGHT = 640
        // How long without a detection before we consider the face gone.
        private const val FACE_DEBOUNCE_MS = 800L
        private const val TICK_MS = 200L
        private const val READING_TEXT_COLOR = 0xFF101820.toInt()
    }
}
