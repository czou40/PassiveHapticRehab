package com.example.phl.sync

import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.phl.BuildConfig
import com.example.phl.data.AppDatabase
import com.example.phl.data.video.VideoSessionRecord
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Video sync worker: uploads the recorded MP4 + face sidecar of every
 * unsynced [VideoSessionRecord] to the score server's media store
 * (`/v1/uploads/init` → chunked `PUT`s → `/finalize`).
 *
 * Resumable by construction: the server keys an upload on (patientId,
 * sessionId), re-PUTs of a chunk overwrite the same slice, and an init for
 * an already-finalized session answers `finalized: true` (treated as
 * success, since the server already has the data). A dropped connection
 * therefore loses at most the in-flight 8 MB chunk, never the recording.
 *
 * Failure policy mirrors [ScoreSyncWorker] ("server issues just skip
 * syncing"): network errors / 422 / 5xx -> retry with backoff; 401/403/400
 * -> hard failure (retries won't help: token or payload problem). Local
 * files are never deleted — the server is a replica.
 */
class VideoSyncWorker(
    context: android.content.Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    /** Outcome of one file upload, for the worker-level decision. */
    private sealed class Outcome {
        object Done : Outcome()            // server confirmed (or already had it)
        object Transient : Outcome()       // network error / 5xx / 422 — retry later
        object Fatal : Outcome()           // 4xx — retrying the same bytes won't help
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val db = AppDatabase.getInstance(applicationContext)
        val rows = db.videoSessionDao().unsynced()
        if (rows.isEmpty()) return@withContext Result.success()

        Log.i(
            TAG,
            "Syncing ${rows.size} video session(s) to ${SyncConfig.SERVER_URL}/v1/uploads"
        )
        var anyTransient = false
        var anyFatal = false
        for (row in rows) {
            when (uploadOne(row, db)) {
                Outcome.Done -> Unit
                Outcome.Transient -> anyTransient = true
                Outcome.Fatal -> anyFatal = true
            }
            // A fatal (auth/payload) failure will not heal by retrying, but
            // it also does not make the *other* rows fail — keep going.
        }
        when {
            anyFatal -> {
                Log.e(TAG, "Video sync hit client errors; not retrying until data/config changes")
                Result.failure()
            }
            anyTransient -> {
                Log.w(TAG, "Video sync partially failed (transient); will retry")
                Result.retry()
            }
            else -> Result.success()
        }
    }

    /** Upload one recording's files. Returns the outcome for the worker.
     * The HTTP calls block, so the whole run happens on Dispatchers.IO
     * (see [doWork]); the suspend DAO calls execute in that same context. */
    private suspend fun uploadOne(row: VideoSessionRecord, db: AppDatabase): Outcome {
        val video = File(row.videoPath)
        if (!video.exists() || video.length() <= 0L) {
            // The local copy is gone (user cleared app storage, SD card,
            // …). Nothing left to send; drop the row from the queue.
            Log.w(TAG, "Local video missing for session ${row.sessionId}; dropping from queue")
            db.videoSessionDao().markSynced(row.sessionId, System.currentTimeMillis(), localDeleted = true)
            return Outcome.Done
        }
        val faceLog = row.faceLogPath?.let(::File)
        val faceLogMissing = faceLog != null && !faceLog.exists()
        if (faceLogMissing) {
            Log.w(TAG, "Face log missing for session ${row.sessionId}; uploading video only")
        }

        val files = buildList {
            add(video)
            if (!faceLogMissing) faceLog?.let(::add)
        }

        val init = try {
            initUpload(row, db, files)
        } catch (e: FatalHttp) {
            Log.e(TAG, "Upload init rejected (HTTP ${e.code}) for ${row.sessionId}: ${e.body}", e)
            return Outcome.Fatal
        } catch (e: Exception) {
            Log.w(TAG, "Upload init failed for ${row.sessionId}, will retry: ${e.message}")
            return Outcome.Transient
        } ?: return Outcome.Done // server already has this session

        val chunkSize = init.chunkSize
        for (fileIdx in files.indices) {
            when (val r = uploadFile(init.uploadId, fileIdx, files[fileIdx], chunkSize)) {
                Outcome.Done -> Unit
                else -> return r
            }
        }

        return try {
            val r = finalizeUpload(init.uploadId)
            if (r.isSuccessful) {
                Log.i(
                    TAG,
                    "Uploaded session ${row.sessionId} (${files.joinToString { it.name }}): ${r.body?.string().orEmpty()}"
                )
                db.videoSessionDao().markSynced(row.sessionId, System.currentTimeMillis())
                Outcome.Done
            } else {
                handleHttpError(r, "finalize", row.sessionId)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Finalize failed for ${row.sessionId}, will retry: ${e.message}")
            Outcome.Transient
        }
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private class InitResult(val uploadId: String, val chunkSize: Long)

    private class FatalHttp(val code: Int, val body: String) : Exception("HTTP $code")

    /** init; returns null when the server reports the session already finalized. */
    private suspend fun initUpload(row: VideoSessionRecord, db: AppDatabase, files: List<File>): InitResult? {
        val body = JsonObject().apply {
            addProperty("apiVersion", SyncConfig.API_VERSION)
            addProperty("patientId", SyncConfig.PATIENT_ID)
            addProperty("sessionId", row.sessionId)
            addProperty("testType", row.testType)
            addProperty("deviceModel", android.os.Build.MODEL)
            addProperty("appVersion", BuildConfig.VERSION_NAME)
            add("metadata", gson.fromJson(row.metadataJson, JsonObject::class.java))
            add(
                "files",
                com.google.gson.JsonArray().apply {
                    files.forEach { f ->
                        add(
                            JsonObject().apply {
                                addProperty("name", f.name)
                                addProperty("sizeBytes", f.length())
                                addProperty("sha256", sha256Hex(f))
                                addProperty("contentType", contentType(f))
                            }
                        )
                    }
                }
            )
        }
        val response = client.newCall(
            Request.Builder()
                .url("${SyncConfig.SERVER_URL}/v1/uploads/init")
                .header("Authorization", "Bearer ${SyncConfig.token}")
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
        ).execute()
        if (!response.isSuccessful) throw mapError(response, "init")
        val json = gson.fromJson(response.body?.string().orEmpty(), InitResponse::class.java)
        if (json == null) throw FatalHttp(502, "empty init response")
        if (json.finalized) {
            Log.i(TAG, "Session ${row.sessionId} already finalized on server; marking synced")
            db.markVideoSynced(row.sessionId, System.currentTimeMillis(), localDeleted = false)
            return null
        }
        return InitResult(json.uploadId, json.chunkSize)
    }

    /** PUT every chunk of [file] at [fileIdx]; chunk re-PUTs are no-op overwrites. */
    private fun uploadFile(uploadId: String, fileIdx: Int, file: File, chunkSize: Long): Outcome {
        val size = file.length()
        val lastChunk = size / chunkSize
        var chunkIdx = 0L
        file.inputStream().use { input ->
            val buf = ByteArray(chunkSize.coerceAtMost(MAX_CHUNK_BYTES).toInt())
            while (true) {
                var n = 0
                var total = 0
                while (total < buf.size) {
                    val read = input.read(buf, total, buf.size - total)
                    if (read < 0) break
                    total += read
                    n = total
                }
                if (n == 0) break
                val outcome = putChunk(uploadId, fileIdx, chunkIdx, buf, n)
                if (outcome != Outcome.Done) return outcome
                chunkIdx += 1
                if (chunkIdx > lastChunk) break
            }
        }
        return Outcome.Done
    }

    private fun putChunk(
        uploadId: String,
        fileIdx: Int,
        chunkIdx: Long,
        buf: ByteArray,
        n: Int
    ): Outcome {
        val request = Request.Builder()
            .url("${SyncConfig.SERVER_URL}/v1/uploads/$uploadId/files/$fileIdx/chunks/$chunkIdx")
            .header("Authorization", "Bearer ${SyncConfig.token}")
            .put(buf.copyOf(n).toRequestBody(OCTET_STREAM))
            .build()
        // One in-process retry for a flaky chunk: the PUT is idempotent.
        val maxTries = 2
        var lastError: Exception? = null
        for (attempt in 0 until maxTries) {
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) return Outcome.Done
                    return when {
                        response.code in 400..499 && response.code != 422 -> {
                            Log.e(
                                TAG,
                                "Chunk PUT rejected (HTTP ${response.code}) for $uploadId/$fileIdx/$chunkIdx: $body"
                            )
                            Outcome.Fatal
                        }
                        else -> {
                            Log.w(
                                TAG,
                                "Chunk PUT ${response.code} for $uploadId/$fileIdx/$chunkIdx, will retry"
                            )
                            Outcome.Transient
                        }
                    }
                }
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Chunk PUT error for $uploadId/$fileIdx/$chunkIdx: ${e.message}")
            }
        }
        lastError?.let { Log.w(TAG, "Giving up on chunk after $maxTries tries; worker will retry") }
        return Outcome.Transient
    }

    private fun finalizeUpload(uploadId: String): okhttp3.Response = client.newCall(
        Request.Builder()
            .url("${SyncConfig.SERVER_URL}/v1/uploads/$uploadId/finalize")
            .header("Authorization", "Bearer ${SyncConfig.token}")
            .post("".toRequestBody(JSON_MEDIA_TYPE))
            .build()
    ).execute()

    private fun handleHttpError(response: okhttp3.Response, what: String, sessionId: String): Outcome {
        val body = runCatching { response.body?.string() }.getOrNull().orEmpty()
        if (response.code in 400..499 && response.code != 422) {
            Log.e(TAG, "$what rejected (HTTP ${response.code}) for $sessionId: $body")
            return Outcome.Fatal
        }
        Log.w(TAG, "$what HTTP ${response.code} for $sessionId, will retry: $body")
        return Outcome.Transient
    }

    private fun mapError(response: okhttp3.Response, what: String): Exception {
        val body = runCatching { response.body?.string() }.getOrNull().orEmpty()
        if (response.code in 400..499) {
            // 422 (incomplete upload) is retryable by design: re-PUT the chunks.
            if (response.code == 422) return Exception("$what HTTP 422: $body")
            return FatalHttp(response.code, body)
        }
        return Exception("$what HTTP ${response.code}: $body")
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private suspend fun AppDatabase.markVideoSynced(sessionId: String, ts: Long, localDeleted: Boolean) {
        videoSessionDao().markSynced(sessionId, ts, localDeleted)
    }

    private fun contentType(f: File): String =
        if (f.name.endsWith(".mp4")) "video/mp4" else "text/csv"

    private fun sha256Hex(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private class InitResponse(
        val uploadId: String,
        val chunkSize: Long,
        val resumed: Boolean = false,
        val finalized: Boolean = false,
    )

    companion object {
        private const val TAG = "VideoSyncWorker"
        private const val MAX_CHUNK_BYTES = 16L * 1024 * 1024 // server-side cap
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val OCTET_STREAM = "application/octet-stream".toMediaType()
        private val gson = Gson()
        // Chunks are ≤8 MB and the face CSV is tiny; 120 s per request is very
        // generous even on a slow clinic connection.
        private val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
