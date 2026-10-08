package com.example.phl.activities

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.example.phl.R
import com.example.phl.data.AppDatabase
import com.example.phl.data.unity.Game5FingerTapResult
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.formatter.ValueFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Historical results + progress for Game 5 (Finger Tapping – Speed).
 * Shown when the player leaves the Game 5 results page and returns to
 * the Android app.
 *
 * Data source: the `game5_finger_tap_result` table (SCORE-DB §4.1), one
 * row per completed session, `tapCounts` = taps per finger round in
 * index/middle/ring/pinkie order.
 */
class Game5ProgressActivity : ComponentActivity() {

    companion object {
        private const val TAG = "Game5ProgressActivity"

        // One chart color per finger, in round order (index, middle, ring, pinkie).
        private val fingerColors = intArrayOf(
            Color.parseColor("#FFD54F"),
            Color.parseColor("#4FC3F7"),
            Color.parseColor("#BA68C8"),
            Color.parseColor("#FF8A65")
        )

        fun launch(context: Context) {
            context.startActivity(Intent(context, Game5ProgressActivity::class.java))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_game5_progress)

        findViewById<Button>(R.id.button_progress_back).setOnClickListener { finish() }
        loadProgress()
    }

    private fun loadProgress() {
        lifecycleScope.launch(Dispatchers.IO) {
            val sessions = runCatching {
                AppDatabase.getInstance(applicationContext)
                    .game5FingerTapResultDao().getAll()
            }.getOrElse { t ->
                Log.e(TAG, "Failed to load Game 5 sessions", t)
                emptyList()
            }
            withContext(Dispatchers.Main) { render(sessions.asReversed()) } // oldest → newest
        }
    }

    private fun render(sessions: List<Game5FingerTapResult>) {
        val chart = findViewById<LineChart>(R.id.chart_game5_progress)
        val emptyView = findViewById<TextView>(R.id.text_progress_empty)
        val sessionsContainer = findViewById<LinearLayout>(R.id.layout_progress_sessions)

        if (sessions.isEmpty()) {
            emptyView.visibility = android.view.View.VISIBLE
            return
        }
        emptyView.visibility = android.view.View.GONE
        chart.visibility = android.view.View.VISIBLE

        buildChart(chart, sessions)
        buildSessionList(sessionsContainer, sessions)
    }

    private fun buildChart(chart: LineChart, sessions: List<Game5FingerTapResult>) {
        val fingerNames = listOf(
            getString(R.string.results_finger_index),
            getString(R.string.results_finger_middle),
            getString(R.string.results_finger_ring),
            getString(R.string.results_finger_pinkie)
        )

        // One data set per finger: taps for that finger round over time.
        val dataSets = fingerNames.mapIndexed { fingerIndex, name ->
            val entries = sessions.mapIndexedNotNull { sessionIndex, session ->
                session.tapCounts.getOrNull(fingerIndex)?.let {
                    Entry(sessionIndex.toFloat(), it.toFloat())
                }
            }
            if (entries.isEmpty()) null else LineDataSet(entries, name).apply {
                color = fingerColors[fingerIndex]
                lineWidth = 3f
                setCircleColor(fingerColors[fingerIndex])
                circleRadius = 4f
                valueTextColor = Color.WHITE
                valueTextSize = 10f
            }
        }.filterNotNull()

        // Bold white line for the average taps per finger, to headline progress.
        val averageEntries = sessions.mapIndexed { index, session ->
            Entry(index.toFloat(), session.averageTapCount.toFloat())
        }
        val averageSet = LineDataSet(averageEntries, getString(R.string.progress_game5_average)).apply {
            color = Color.WHITE
            lineWidth = 5f
            setCircleColor(Color.WHITE)
            circleRadius = 3f
            valueTextColor = Color.WHITE
            valueTextSize = 10f
        }

        chart.data = LineData(dataSets + averageSet)

        val dateFormatter = DateTimeFormatter.ofPattern("MMM d")
        chart.xAxis.valueFormatter = object : ValueFormatter() {
            override fun getFormattedValue(value: Float): String {
                val session = sessions.getOrNull(value.toInt()) ?: return ""
                val date = LocalDate.ofInstant(
                    Instant.ofEpochMilli(session.startTime), ZoneId.systemDefault()
                )
                return date.format(dateFormatter)
            }
        }
        chart.xAxis.setLabelCount(sessions.size, true)
        chart.xAxis.position = XAxis.XAxisPosition.BOTTOM
        chart.xAxis.axisMinimum = 0f
        chart.xAxis.axisMaximum = (sessions.size - 1).toFloat()
        chart.xAxis.textColor = Color.WHITE
        chart.xAxis.setDrawGridLines(false)
        chart.axisRight.isEnabled = false
        chart.axisLeft.textColor = Color.WHITE
        chart.description.isEnabled = false
        chart.legend.textColor = Color.WHITE
        chart.legend.setFormSize(12f)
        chart.invalidate()
    }

    private fun buildSessionList(container: LinearLayout, sessions: List<Game5FingerTapResult>) {
        val dateFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy")
        // Newest first in the list.
        sessions.asReversed().forEach { session ->
            val date = LocalDate.ofInstant(
                Instant.ofEpochMilli(session.startTime), ZoneId.systemDefault()
            ).format(dateFormatter)

            val header = TextView(this).apply {
                text = getString(R.string.progress_game5_session_header, date, session.averageTapCount)
                textSize = 20f
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            container.addView(header)

            val fingerNames = listOf(
                getString(R.string.results_finger_index),
                getString(R.string.results_finger_middle),
                getString(R.string.results_finger_ring),
                getString(R.string.results_finger_pinkie)
            )
            val detail = session.tapCounts.mapIndexedNotNull { index, taps ->
                (fingerNames.getOrNull(index) ?: getString(R.string.results_round, index + 1))
                    .let { "$it: ${taps.toLong()}" }
            }.joinToString("  ·  ")
            container.addView(
                TextView(this).apply {
                    text = detail
                    textSize = 15f
                    setTextColor(Color.parseColor("#E0F2F1"))
                }
            )
        }
    }

}
