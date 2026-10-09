package com.example.phl.utils

import android.content.Context
import com.example.phl.data.AppDatabase
import com.example.phl.data.unity.BaseUnityGameResultDao
import com.example.phl.data.unity.Game1ScoreDto
import com.example.phl.data.unity.Game5FingerTapResult
import com.example.phl.data.unity.Game5FingerTapResultDao
import com.example.phl.data.unity.Game5ScoreDto
import com.example.phl.data.unity.IUnityGameResult
import com.example.phl.data.unity.ShoulderExtensionFlexionResult
import com.example.phl.data.unity.ShoulderExtensionFlexionResultDao
import com.google.gson.Gson
import java.util.UUID

/**
 * Single registry mapping Unity `Game` enum names (the cross-language wire
 * contract, SCORE-DB §4.3) to a deserializer producing a concrete
 * IUnityGameResult, and to the DAO that persists it.
 *
 * Rules:
 * - Unity `Game` enum names are the wire format; rename only with a version bump.
 * - Unmapped games return null here; the caller must log loudly and fall back
 *   to a RawScoreRecord so no session is lost.
 */
object GameResultMapper {

    private val gson = Gson()

    private val deserializers: Map<String, (String) -> IUnityGameResult> = mapOf(
        "Game1" to { json ->
            val dto = gson.fromJson(json, Game1ScoreDto::class.java)
                ?: throw IllegalArgumentException("Failed to parse Game1 score JSON")
            if (dto.minAngles.isNullOrEmpty() || dto.maxAngles.isNullOrEmpty()) {
                throw IllegalArgumentException("Game1 score JSON is missing minAngles/maxAngles")
            }
            if (dto.minAngles.size != dto.maxAngles.size) {
                throw IllegalArgumentException("Game1 score JSON: minAngles/maxAngles size mismatch")
            }
            val startTime = dto.startTime ?: -1L
            val endTime = dto.endTime ?: -1L
            if (endTime <= startTime) {
                throw IllegalArgumentException("Game1 score JSON: endTime must be after startTime")
            }
            ShoulderExtensionFlexionResult(
                minAngles = dto.minAngles,
                maxAngles = dto.maxAngles,
                sessionId = UUID.randomUUID().toString(), // device mints sessionId (SCORE-DB §6.2)
                startTime = startTime,
                endTime = endTime
            )
        },
        "Game5" to { json ->
            val dto = gson.fromJson(json, Game5ScoreDto::class.java)
                ?: throw IllegalArgumentException("Failed to parse Game5 score JSON")
            if (dto.fingerTapCount.isNullOrEmpty()) {
                throw IllegalArgumentException("Game5 score JSON is missing fingerTapCount")
            }
            Game5FingerTapResult(
                tapCounts = dto.fingerTapCount,
                sessionId = UUID.randomUUID().toString(), // device mints sessionId (SCORE-DB §6.2)
                startTime = dto.startTime,
                endTime = dto.endTime
            )
        }
    )

    /** @return the deserializer for this Unity game name, or null if unmapped. */
    fun deserializerFor(game: String): ((String) -> IUnityGameResult)? = deserializers[game]

    /** @return the DAO for a concrete entity type, or null if unmapped. */
    fun daoFor(
        context: Context,
        entity: IUnityGameResult
    ): BaseUnityGameResultDao<out IUnityGameResult>? = when (entity) {
        is ShoulderExtensionFlexionResult -> AppDatabase.getInstance(context).shoulderExtensionFlexionResultDao()
        is Game5FingerTapResult -> AppDatabase.getInstance(context).game5FingerTapResultDao()
        else -> null
    }
}
