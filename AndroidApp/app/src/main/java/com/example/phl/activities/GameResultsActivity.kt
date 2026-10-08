package com.example.phl.activities

import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import com.example.phl.R
import com.google.gson.Gson

/**
 * Basic Android page that shows the score from a finished Unity game.
 * Launched by [MainUnityActivity] when the Unity side sends a
 * `sendCompoundScore` command (e.g. at the end of Game 5).
 */
class GameResultsActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SCORE_JSON = "score_json"
        private const val TAG = "GameResultsActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_game_results)

        val titleView = findViewById<TextView>(R.id.text_results_title)
        val scoreLabel = findViewById<TextView>(R.id.text_results_score_label)
        val scoreValue = findViewById<TextView>(R.id.text_results_score)
        val roundsContainer = findViewById<LinearLayout>(R.id.layout_results_rounds)

        val json = intent.getStringExtra(EXTRA_SCORE_JSON)
        if (json.isNullOrEmpty()) {
            Log.e(TAG, "No score JSON received")
            titleView.text = getString(R.string.results_title)
            scoreLabel.visibility = TextView.GONE
            scoreValue.text = getString(R.string.results_unavailable)
            findViewById<Button>(R.id.button_results_back).setOnClickListener { finish() }
            return
        }

        try {
            val data = Gson().fromJson(json, UnityScorePayload::class.java)

            // After Game 5, going back from this page lands on the
            // historical results / progress screen.
            findViewById<Button>(R.id.button_results_back).setOnClickListener {
                if (data.game == "Game5") {
                    Game5ProgressActivity.launch(this)
                }
                finish()
            }

            titleView.text = when (data.game) {
                "Game5" -> getString(R.string.results_game_finger_tapping)
                else -> data.game?.replaceFirstChar { it.uppercase() } ?: getString(R.string.results_title)
            }

            // Game 5 rounds are played in this order: index, middle, ring, pinkie.
            val roundNames = when (data.game) {
                "Game5" -> listOf(
                    getString(R.string.results_finger_index),
                    getString(R.string.results_finger_middle),
                    getString(R.string.results_finger_ring),
                    getString(R.string.results_finger_pinkie)
                )
                else -> emptyList()
            }

            when {
                data.fingerTapCount != null -> {
                    roundsContainer.visibility = LinearLayout.VISIBLE
                    data.fingerTapCount.forEachIndexed { index, taps ->
                        val name = roundNames.getOrNull(index)
                            ?: getString(R.string.results_round, index + 1)
                        roundsContainer.addView(buildRoundRow(
                            name,
                            getString(R.string.results_taps_count, taps.toLong())
                        ))
                    }
                }
                data.minAngles != null && data.maxAngles != null -> {
                    roundsContainer.visibility = LinearLayout.VISIBLE
                    (0 until minOf(data.minAngles.size, data.maxAngles.size)).forEach { index ->
                        roundsContainer.addView(buildRoundRow(
                            getString(R.string.results_round, index + 1),
                            getString(
                                R.string.results_angle_range,
                                data.minAngles[index],
                                data.maxAngles[index]
                            )
                        ))
                    }
                }
                else -> roundsContainer.visibility = LinearLayout.GONE
            }

            // More descriptive label for games where the score is an average.
            if (data.game == "Game5") {
                scoreLabel.text = getString(R.string.results_average_taps)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse score JSON: $json", e)
            scoreLabel.visibility = TextView.GONE
            scoreValue.text = getString(R.string.results_unavailable)
            findViewById<Button>(R.id.button_results_back).setOnClickListener { finish() }
        }
    }

    private fun buildRoundRow(label: String, value: String): TextView {
        return TextView(this).apply {
            text = "$label:  $value"
            textSize = 28f
            setTextColor(android.graphics.Color.WHITE)
            setPadding(0, (16 * resources.displayMetrics.density).toInt(), 0, 0)
        }
    }
}

/**
 * Shape of the JSON sent from Unity (see GameScore / Game5Score in
 * UnityGame/Assets/Scripts/GameManager.cs). Field names are camelCased.
 */
data class UnityScorePayload(
    val game: String? = null,
    val numRounds: Int = 0,
    val score: Int = 0,
    val startTime: Long? = null,
    val endTime: Long? = null,
    val fingerTapCount: List<Double>? = null,
    val minAngles: List<Double>? = null,
    val maxAngles: List<Double>? = null
)
