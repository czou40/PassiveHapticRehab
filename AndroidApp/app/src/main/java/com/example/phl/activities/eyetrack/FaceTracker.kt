package com.example.phl.activities.eyetrack

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import androidx.camera.core.ImageProxy
import com.example.phl.utils.PoseLandmarkerHelper
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult

/**
 * Face-presence check for the eye tracking test, built on the app's
 * existing [PoseLandmarkerHelper] — the same MediaPipe pipeline the other
 * games run through [com.example.phl.services.MediaPipeService]. The pose
 * model also tracks the face (nose, eyes, mouth landmarks), so a face in
 * front of the front camera yields those landmarks. Presence is judged from
 * the landmarks' positions.
 *
 * Uses [RunningMode.IMAGE] with the CPU delegate and the
 * pose_landmarker_lite model. [create], [analyze] and [close] must all run on
 * the *same single* executor thread: MediaPipe landmarkers must be created on
 * the thread that uses them. [analyze] runs one blocking detection and always
 * closes the [ImageProxy].
 */
class FaceTracker(private val context: Context) {

    // Built lazily by [create] so the landmarker is constructed on the executor
    // thread that will run it. PoseLandmarkerHelper also builds a landmarker in
    // its init block, so setup is skipped when it already succeeded.
    private var helper: PoseLandmarkerHelper? = null
    private var creationFailed = false

    val isReady: Boolean
        get() = helper?.isClose() == false

    /**
     * (Re)creates the landmarker on the calling thread. Returns true when the
     * helper is usable. Must be called on the analyzer's executor thread.
     */
    fun create(): Boolean {
        val existing = helper
        if (existing != null && !existing.isClose()) return true
        // Don't retry a construction that already failed: a fresh
        // PoseLandmarkerHelper builds a landmarker in its init block, and
        // retrying on every frame would be very expensive.
        if (creationFailed) return false
        helper = PoseLandmarkerHelper(
            context = context,
            runningMode = RunningMode.IMAGE,
            currentModel = PoseLandmarkerHelper.MODEL_POSE_LANDMARKER_LITE,
            currentDelegate = PoseLandmarkerHelper.DELEGATE_CPU,
            poseLandmarkerHelperListener = null
        )
        val ok = !helper!!.isClose()
        if (!ok) creationFailed = true
        return ok
    }

    /**
     * Runs one detection on [image] and reports whether a face is in frame.
     * [onFaceDetected] is invoked on the calling thread.
     */
    fun analyze(image: ImageProxy, onFaceDetected: (Boolean) -> Unit) {
        var present = false
        try {
            // Guarantees the landmarker exists on this thread even if create()
            // was never called or a previous setup failed.
            create()
            present = faceInFrameFromFrame(image)
        } catch (e: Exception) {
            Log.e(TAG, "Face detection failed", e)
        }
        onFaceDetected(present)
    }

    fun close() {
        helper?.clearPoseLandmarker()
        helper = null
        // Allow a subsequent run to attempt setup again.
        creationFailed = false
    }

    /**
     * Converts the CameraX [ImageProxy] and runs one pose detection on the
     * result.
     *
     * NOTE: unlike [com.example.phl.services.MediaPipeService] this is
     * stride-aware. CameraX pads each RGBA row (rowStride > width * 4), and
     * copying a padded buffer straight into a width*height bitmap shears the
     * image diagonally, which makes MediaPipe see noise and find no pose.
     * MediaPipeService gets away with the naive copy only because the 4:3
     * resolutions it selects happen to come back tightly packed.
     */
    private fun faceInFrameFromFrame(image: ImageProxy): Boolean {
        // Read everything needed off the ImageProxy up front: image.use below
        // closes it, and touching image.planes after close throws
        // "Image is already closed".
        val rotation = image.imageInfo.rotationDegrees
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val frameWidth = image.width
        val frameHeight = image.height
        val rowPadding = rowStride - pixelStride * frameWidth

        // Bitmap wide enough to hold a full padded row, then crop the padding
        // off so the pixels line up with the real image.
        val paddedWidth = frameWidth + rowPadding / pixelStride
        val bitmapBuffer = Bitmap.createBitmap(
            paddedWidth, frameHeight, Bitmap.Config.ARGB_8888
        )
        image.use { bitmapBuffer.copyPixelsFromBuffer(plane.buffer) }

        val cropped = if (rowPadding == 0) {
            bitmapBuffer
        } else {
            Bitmap.createBitmap(bitmapBuffer, 0, 0, frameWidth, frameHeight).also {
                bitmapBuffer.recycle()
            }
        }

        val matrix = Matrix().apply {
            // Rotate the frame to the same direction it'll be shown in.
            postRotate(rotation.toFloat())
            // Flip image for the front camera.
            postScale(-1f, 1f, frameWidth.toFloat(), frameHeight.toFloat())
        }
        val rotatedBitmap = Bitmap.createBitmap(
            cropped, 0, 0, cropped.width, cropped.height,
            matrix, true
        )
        cropped.recycle()

        val activeHelper = helper ?: return false
        val bundle = activeHelper.detectImage(rotatedBitmap)
        rotatedBitmap.recycle()
        val result = bundle?.results?.firstOrNull() ?: return false
        return faceInFrame(result)
    }

    /**
     * A face counts as in frame when the pose was detected and the facial
     * pose landmarks (nose, both eyes, mouth) actually sit inside the frame.
     * [PoseLandmarkerResult.landmarks] returns 511 landmarks per pose: the
     * first 33 are the pose landmarks (same order as the Pose task:
     * 0 nose, 1-3 left eye, 4-6 right eye, 9-10 mouth), the rest are the
     * face-mesh landmarks.
     *
     * Presence is decided the same way the working pipeline does it
     * (MediaPipeService.onPoseLandmarkerResults treats a non-empty landmark
     * list as "detected"), NOT on the visibility score: the pose landmarker
     * routinely reports low/zero visibility for landmarks when the rest of
     * the body is out of frame, so gating on a visibility threshold would
     * make a perfectly visible face read as "no face".
     */
    private fun faceInFrame(result: PoseLandmarkerResult): Boolean {
        val poses = result.landmarks()
        if (poses.isEmpty()) return false
        val landmarks = poses[0]
        val faceIndices = intArrayOf(0, 2, 5, 9, 10)
        var inFrame = 0
        for (i in faceIndices) {
            if (i >= landmarks.size) continue
            val lm = landmarks[i]
            val x = lm.x()
            val y = lm.y()
            // MediaPipe normalized coords: allow a small slack past the edge
            // so a face at the border still counts.
            if (x >= -EDGE_SLACK && x <= 1f + EDGE_SLACK &&
                y >= -EDGE_SLACK && y <= 1f + EDGE_SLACK
            ) {
                inFrame++
            }
        }
        return inFrame * 2 >= faceIndices.size
    }

    companion object {
        private const val TAG = "FaceTracker"
        private const val EDGE_SLACK = 0.05f
    }
}
