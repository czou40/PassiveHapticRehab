package com.example.phl.utils

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.phl.activities.MainUnityActivity
import com.example.phl.data.AppDatabase
import com.example.phl.data.unity.BaseUnityGameResultDao
import com.example.phl.data.unity.IUnityGameResult
import com.example.phl.data.unity.RawScoreRecord
import com.example.phl.sync.ScoreSyncScheduler
import com.google.gson.Gson
import java.util.UUID
import com.unity3d.player.UnityPlayer
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

class UnityAPI {
    enum class Scene {
        GAME_1,
        GAME_2,
        GAME_3,
        GAME_3_FingerFlexion,
        GAME_4,
        GAME_5,
        None
    }

    companion object {
        fun launchUnityActivity(context: Context, scene: Scene) {
            if (scene == Scene.None) return

            // Why is this an intent?? The intent just calls back to `loadStartScene()`
            val intent = Intent(context, MainUnityActivity::class.java)
            Log.d("UnityAPI", "Launching Unity Activity with scene: ${scene.name}")
            intent.putExtra("loadScene", scene.name)
            context.startActivity(intent)

//            loadStartScene(scene)
        }

        fun loadStartScene(scene: Scene, pause: Boolean = true) {
            Log.i("UnityAPI","Attempting to load unity scene ${scene.name}")
            // Map scene enum to the scene's name in unity
            var unitySceneName = ""
            when (scene) {
                Scene.GAME_1 -> {
                    unitySceneName = "StartScene1"
                }

                Scene.GAME_2 -> {
                    unitySceneName = "StartScene2"
                }

                Scene.GAME_3 -> {
                    unitySceneName = "Game3"
                }

                Scene.GAME_3_FingerFlexion -> {
                    unitySceneName = "Game3FingerFlexion"
                }

                Scene.GAME_4 -> {
                    unitySceneName = "Game4"
                }
                Scene.GAME_5 -> {
                    unitySceneName = "Game5-FingerTapSpeed"
                }

                Scene.None -> {
                    // Do nothing
                }
            }

            // Load the scene
            UnityPlayer.UnitySendMessage(
                "GameManager",
                "ReceiveCommand",
                if (pause) "pload $unitySceneName" else "load $unitySceneName"
            )

        }


        fun pauseGame() {
            UnityPlayer.UnitySendMessage(
                "GameManager", "ReceiveCommand", "pause"
            )
        }

        fun resumeGame() {
            UnityPlayer.UnitySendMessage(
                "GameManager", "ReceiveCommand", "resume"
            )
        }

        fun processCommand(context: Context, command: String, callback: CommandCallback) {
            val parts = command.split("\\|".toRegex()).dropLastWhile { it.isEmpty() }.toTypedArray()
            assert(parts.size == 3)
            val commandType = parts[0]
            val game = parts[1]
            val json = parts[2]
            Log.d("UnityAPI", "Processing command: $commandType for game: $game with json: $json")
            when (commandType) {
                "sendCompoundScore" -> saveGameResult(context, game, json, callback)
                else ->  {
                    callback.onFailure("Unknown command type: $commandType", CallBackOperation.NONE)
                }
            }
        }

        @Suppress("UNCHECKED_CAST")
        private suspend fun <T:IUnityGameResult> insertResultToDatabase(context: Context, entity:T) {
            val dao = GameResultMapper.daoFor(context, entity) as? BaseUnityGameResultDao<T>
                ?: throw IllegalStateException("No DAO mapped for entity: $entity")
            dao.insert(entity)
            Log.d("UnityAPI", "Inserted game result to database: $entity")
        }

        /**
         * Fallback capture (SCORE-DB §4.5): persist the verbatim Unity JSON so
         * a session is never dropped because a typed mapping is missing.
         */
        private suspend fun saveRawScoreRecord(context: Context, game: String, json: String) {
            val dto = Gson().fromJson(json, Map::class.java) as? Map<*, *>
            val record = RawScoreRecord(
                sessionId = UUID.randomUUID().toString(),
                game = game,
                startTime = (dto?.get("startTime") as? Number)?.toLong() ?: -1L,
                endTime = (dto?.get("endTime") as? Number)?.toLong() ?: -1L,
                scoreJson = json
            )
            AppDatabase.getInstance(context).rawScoreRecordDao().insert(record)
            Log.w("UnityAPI", "Saved raw score record for unmapped game: $game (id=${record.id})")
        }

        @OptIn(DelicateCoroutinesApi::class)
        private fun saveGameResult(context: Context, game: String, json: String, callback: CommandCallback) {
            // Save game result to database
            Log.d("UnityAPI", "Saving game result for game: $game with json: $json")
            val deserializer = GameResultMapper.deserializerFor(game)
            Log.d("UnityAPI", "Deserializer for game: $game -> ${if (deserializer != null) "mapped" else "UNMAPPED"}")
            if (deserializer != null) {
                // Save result to database
                GlobalScope.launch(Dispatchers.IO) {
                    try {
                        val result = deserializer(json)
                        Log.d("UnityAPI", "Parsed game result: $result")
                        insertResultToDatabase(context, result)
                        // Push the fresh record to the score server promptly
                        // (SCORE-DB §6.2); the periodic job is the safety net.
                        // Non-fatal: a WorkManager hiccup must never hide the
                        // player's results.
                        runCatching { ScoreSyncScheduler.triggerAfterGame(context) }
                            .onFailure { Log.w("UnityAPI", "Score sync trigger failed (non-fatal)", it) }
                        // Game1 has a progress visualization page; other games
                        // still fall back to the results page (SCORE-DB §4.2
                        // dashboard work is pending).
                        when (game) {
                            "Game1" -> callback.onSuccess("Game result saved successfully", CallBackOperation.LOAD_PROGRESS_VISUALIZATION)
                            else -> callback.onSuccess(json, CallBackOperation.SHOW_GAME_RESULTS)
                        }
                    } catch (e: Exception) {
                        Log.e("UnityAPI", "Failed to save game result: ${e.message}")
                        // Still show the results screen: the session was played,
                        // the player should see their score even if the save failed.
                        callback.onFailure(
                            "Failed to save game result: ${e.message}",
                            CallBackOperation.SHOW_GAME_RESULTS,
                            json
                        )
                    }
                }
            } else {
                // No database mapping for this game: log loudly and capture the
                // session as a RawScoreRecord so it is never lost (SCORE-DB §4.3/§4.5).
                Log.e("UnityAPI", "No database mapping for game: $game — saving raw score record. JSON: $json")
                GlobalScope.launch(Dispatchers.IO) {
                    try {
                        saveRawScoreRecord(context, game, json)
                        callback.onSuccess(json, CallBackOperation.SHOW_GAME_RESULTS)
                    } catch (e: Exception) {
                        Log.e("UnityAPI", "Failed to save raw score record: ${e.message}")
                        callback.onSuccess(json, CallBackOperation.SHOW_GAME_RESULTS)
                    }
                }
            }
        }
    }

    enum class CallBackOperation {
        LOAD_PROGRESS_VISUALIZATION,
        SHOW_GAME_RESULTS,
        QUIT,
        NONE
    }

    interface CommandCallback {
        fun onSuccess(message: String, operation: CallBackOperation)
        fun onFailure(error: String, operation: CallBackOperation, message: String = "")
    }
}