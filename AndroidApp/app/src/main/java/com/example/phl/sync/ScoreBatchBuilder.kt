package com.example.phl.sync

import com.example.phl.data.unity.Game5FingerTapResult
import com.example.phl.data.unity.ShoulderExtensionFlexionResult
import com.google.gson.Gson

/**
 * Wire-format DTOs for `POST /v1/scores` (SCORE-DB §6.2). Field names are the
 * cross-language contract: they must match the server's Pydantic models and
 * the payload field names mirror the local Room tables (camelCase), so the
 * entity instances can be posted verbatim as `payload`.
 */
data class ScoreRecordBody(
    val game: String,        // Unity `Game` enum name (wire contract)
    val sessionId: String,   // idempotency key, device-minted UUID
    val payload: Any         // the full local table row
)

data class ScoreBatchBody(
    val apiVersion: Int,
    val patientId: String,
    val deviceModel: String,
    val appVersion: String,
    val records: List<ScoreRecordBody>
)

object ScoreBatchBuilder {

    private val gson = Gson()

    /**
     * @return a batch ready to POST, or null when there is nothing to sync.
     * `deviceModel`/`appVersion` are passed in (not read from [android.os.Build]
     * / BuildConfig here) so the builder stays unit-testable.
     */
    fun build(
        shoulders: List<ShoulderExtensionFlexionResult>,
        taps: List<Game5FingerTapResult>,
        deviceModel: String,
        appVersion: String
    ): ScoreBatchBody? {
        val records =
            shoulders.map { ScoreRecordBody("Game1", it.sessionId, it) } +
                taps.map { ScoreRecordBody("Game5", it.sessionId, it) }
        if (records.isEmpty()) return null
        return ScoreBatchBody(SyncConfig.API_VERSION, SyncConfig.PATIENT_ID, deviceModel, appVersion, records)
    }

    fun toJson(batch: ScoreBatchBody): String = gson.toJson(batch)
}
