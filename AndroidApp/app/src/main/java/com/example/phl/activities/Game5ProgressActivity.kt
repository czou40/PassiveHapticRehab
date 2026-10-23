package com.example.phl.activities

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.View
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
import com.github.mikephil.charting.interfaces.datasets.ILineDataSet
import com.github.mikephil.charting.formatter.ValueFormatter
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * End-of-game score reporting screen for Game 5 (Finger Tapping – Speed).
 * Launched directly when the player exits Game 5: the session that just
 * finished is shown as a large "This Session" block on top, with the
 * per-finger tap trend chart and all previous sessions below/beside it.
 *
 * Data source: the `game5_finger_tap_result` table (SCORE-DB §4.1), one
 * row per completed session, `tapCounts` = taps per finger round in
 * index/middle/ring/pinkie order.
 */
class Game5ProgressActivity : ComponentActivity() {

    companion object {
        private const val TAG = "Game5ProgressActivity"
        const val EXTRA_SCORE_JSON = "extra_score_json"

        // One chart color per finger, in round order (index, middle, ring, pinkie).
        private val fingerColors = intArrayOf(
            Color.parseColor("#FFD54F"),
            Color.parseColor("#4FC3F7"),
            Color.parseColor("#BA68C8"),
            Color.parseColor("#FF8A65")
        )

        fun launch(context: Context, scoreJson: String? = null) {
            context.startActivity(
                Intent(context, Game5ProgressActivity::class.java).apply {
                    scoreJson?.let { putExtra(EXTRA_SCORE_JSON, it) }
                }
            )
        }

        /** Mirror of Unity's Game5Score wire format (SCORE-DB §6.3). */
        data class ScorePayload(
            val game: String = "",
            val score: Double = 0.0,
            val startTime: Long = 0L,
            val endTime: Long = 0L,
            val fingerTapCount: List<Double> = emptyList()
        )
    }

    // Last rendered data, kept so the active view's chart can be rebuilt
    // when the user toggles views (charts must not be laid out while hidden).
    private var allSessions: List<Game5FingerTapResult> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_game5_progress)

        findViewById<Button>(R.id.button_progress_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.button_simple_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.button_view_simple).setOnClickListener { setView(simple = true) }
        findViewById<Button>(R.id.button_view_advanced).setOnClickListener { setView(simple = false) }
        setView(simple = true) // Simple is the default view
        loadProgress()
    }

    /**
     * Switches between the Simple view (avatar + message + single
     * average-over-time chart with trendline) and the Advanced view
     * (per-finger breakdown chart + full session list).
     */
    private fun setView(simple: Boolean) {
        findViewById<View>(R.id.layout_view_simple).visibility = if (simple) View.VISIBLE else View.GONE
        findViewById<View>(R.id.layout_view_advanced).visibility = if (simple) View.GONE else View.VISIBLE
        styleToggleButton(R.id.button_view_simple, simple)
        styleToggleButton(R.id.button_view_advanced, !simple)

        // Rebuild the newly visible chart so it measures with real dimensions.
        if (allSessions.isNotEmpty()) {
            if (simple) {
                buildSimpleChart(findViewById(R.id.chart_game5_simple), allSessions)
            } else {
                buildChart(findViewById(R.id.chart_game5_progress), allSessions)
            }
        }
    }

    private fun styleToggleButton(buttonId: Int, active: Boolean) {
        findViewById<Button>(buttonId).backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (active) "#00897B" else "#42FFFFFF")
        )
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
            withContext(Dispatchers.Main) { render(sessions.asReversed()) } // newest → oldest
        }
    }

    private fun parseCurrentSession(): Game5FingerTapResult? {
        val json = intent.getStringExtra(EXTRA_SCORE_JSON) ?: return null
        return runCatching {
            val p = Gson().fromJson(json, ScorePayload::class.java) ?: return null
            if (p.fingerTapCount.isEmpty()) return null
            Game5FingerTapResult(
                id = 0,
                sessionId = UUID.randomUUID().toString(),
                startTime = p.startTime,
                endTime = p.endTime,
                tapCounts = p.fingerTapCount
            )
        }.getOrNull()
    }

    private fun render(dbSessionsNewestFirst: List<Game5FingerTapResult>) {
        val thisSessionLayout = findViewById<LinearLayout>(R.id.layout_this_session)
        val thisSessionStats = findViewById<LinearLayout>(R.id.layout_this_session_stats)
        val chart = findViewById<LineChart>(R.id.chart_game5_progress)
        val emptyView = findViewById<TextView>(R.id.text_progress_empty)
        val sessionsContainer = findViewById<LinearLayout>(R.id.layout_progress_sessions)

        // The session that just finished: prefer the fresh intent payload
        // (works even before/without the DB row), else the newest stored row.
        val current = parseCurrentSession()
            ?: dbSessionsNewestFirst.firstOrNull()
        val storedCurrent = current?.let { c ->
            dbSessionsNewestFirst.firstOrNull { it.startTime == c.startTime && it.tapCounts == c.tapCounts }
        }

        val all: List<Game5FingerTapResult> = if (current != null && storedCurrent == null) {
            (dbSessionsNewestFirst + current).sortedBy { it.startTime }
        } else {
            dbSessionsNewestFirst.sortedBy { it.startTime }
        }
        val shownCurrent = storedCurrent ?: current
        val simpleEmptyView = findViewById<TextView>(R.id.text_simple_empty)

        if (shownCurrent == null) {
            emptyView.visibility = View.VISIBLE
            simpleEmptyView.visibility = View.VISIBLE
            return
        }
        emptyView.visibility = View.GONE
        simpleEmptyView.visibility = View.GONE

        allSessions = all
        buildThisSession(thisSessionLayout, thisSessionStats, shownCurrent)
        buildChart(chart, all)
        buildSessionList(sessionsContainer, all.filterNot { it === shownCurrent })
        if (findViewById<View>(R.id.layout_view_simple).visibility == View.VISIBLE) {
            buildSimpleChart(findViewById(R.id.chart_game5_simple), all)
        }
    }

    /**
     * Simple-view chart: one line for the average taps per finger across
     * all sessions (oldest → newest), plus a dashed linear-regression
     * trendline to headline the direction of progress.
     */
    private fun buildSimpleChart(chart: LineChart, sessions: List<Game5FingerTapResult>) {
        if (sessions.isEmpty()) {
            chart.visibility = View.GONE
            return
        }
        chart.visibility = View.VISIBLE

        val averageEntries = sessions.mapIndexed { index, session ->
            Entry(index.toFloat(), session.averageTapCount.toFloat())
        }
        val averageSet = LineDataSet(averageEntries, getString(R.string.progress_game5_average)).apply {
            color = Color.WHITE
            lineWidth = 5f
            setCircleColor(Color.WHITE)
            circleRadius = 4f
            valueTextColor = Color.WHITE
            valueTextSize = 12f
        }

        val dataSets = mutableListOf<ILineDataSet>(averageSet)

        // Least-squares trendline over the average series (needs ≥ 2 points).
        if (sessions.size >= 2) {
            val n = sessions.size
            val xs = (0 until n).map { it.toDouble() }
            val ys = sessions.map { it.averageTapCount.toDouble() }
            val meanX = xs.average()
            val meanY = ys.average()
            val denom = xs.sumOf { (it - meanX) * (it - meanX) }
            val slope = if (denom > 0.0) xs.zip(ys).sumOf { (x, y) -> (x - meanX) * (y - meanY) } / denom else 0.0
            val intercept = meanY - slope * meanX
            dataSets += LineDataSet(
                listOf(Entry(0f, intercept.toFloat()), Entry((n - 1).toFloat(), (intercept + slope * (n - 1)).toFloat())),
                getString(R.string.progress_game5_trend)
            ).apply {
                color = Color.parseColor("#80DEEA")
                lineWidth = 2.5f
                enableDashedLine(7f, 12f, 0f) // (lineSpace, lineLength, linePhase)
                setDrawValues(false)
                setDrawCircles(false)
            }
        }

        chart.data = LineData(dataSets)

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
        chart.xAxis.axisMaximum = (sessions.size - 1).coerceAtLeast(1).toFloat()
        chart.xAxis.textColor = Color.WHITE
        chart.xAxis.setDrawGridLines(false)
        chart.axisRight.isEnabled = false
        chart.axisLeft.textColor = Color.WHITE
        chart.description.isEnabled = false
        chart.legend.textColor = Color.WHITE
        chart.legend.setFormSize(12f)
        chart.invalidate()
    }

    /** Large block on top: average + one big number per finger. */
    private fun buildThisSession(
        container: LinearLayout,
        stats: LinearLayout,
        session: Game5FingerTapResult
    ) {
        container.visibility = View.VISIBLE
        stats.removeAllViews()

        addStatBlock(stats, getString(R.string.progress_game5_average), String.format("%.1f", session.averageTapCount))
        session.tapCounts.forEachIndexed { index, taps ->
            val label = when (index) {
                0 -> getString(R.string.progress_game5_finger_index)
                1 -> getString(R.string.progress_game5_finger_middle)
                2 -> getString(R.string.progress_game5_finger_ring)
                else -> getString(R.string.progress_game5_finger_pinkie)
            }
            addStatBlock(stats, label, taps.toLong().toString())
        }
    }

    private fun addStatBlock(container: LinearLayout, label: String, value: String) {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        block.addView(
            TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(Color.parseColor("#B2DFDB"))
            }
        )
        block.addView(
            TextView(this).apply {
                text = value
                textSize = 36f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
            }
        )
        container.addView(block)
    }

    private fun buildChart(chart: LineChart, sessions: List<Game5FingerTapResult>) {
        if (sessions.isEmpty()) {
            chart.visibility = View.GONE
            return
        }
        chart.visibility = View.VISIBLE

        val fingerNames = listOf(
            getString(R.string.progress_game5_finger_index),
            getString(R.string.progress_game5_finger_middle),
            getString(R.string.progress_game5_finger_ring),
            getString(R.string.progress_game5_finger_pinkie)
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
        chart.xAxis.axisMaximum = (sessions.size - 1).coerceAtLeast(1).toFloat()
        chart.xAxis.textColor = Color.WHITE
        chart.xAxis.setDrawGridLines(false)
        chart.axisRight.isEnabled = false
        chart.axisLeft.textColor = Color.WHITE
        chart.description.isEnabled = false
        chart.legend.textColor = Color.WHITE
        chart.legend.setFormSize(12f)
        chart.invalidate()
    }

    private fun buildSessionList(container: LinearLayout, previousNewestFirst: List<Game5FingerTapResult>) {
        val dateFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy")
        val timeFormatter = DateTimeFormatter.ofPattern("h:mm a")
        val fingerNames = listOf(
            getString(R.string.progress_game5_finger_index),
            getString(R.string.progress_game5_finger_middle),
            getString(R.string.progress_game5_finger_ring),
            getString(R.string.progress_game5_finger_pinkie)
        )

        previousNewestFirst.forEach { session ->
            val instant = Instant.ofEpochMilli(session.startTime)
            val zone = ZoneId.systemDefault()
            val date = LocalDate.ofInstant(instant, zone).format(dateFormatter)
            val time = LocalTime.ofInstant(instant, zone).format(timeFormatter)

            val durationMs = (session.endTime - session.startTime).coerceAtLeast(0L)
            val duration = getString(
                R.string.progress_game5_duration,
                (durationMs / 60_000L).toInt(),
                ((durationMs % 60_000L) / 1_000L).toInt()
            )

            container.addView(
                TextView(this).apply {
                    text = getString(R.string.progress_game5_session_header, date, time)
                    textSize = 19f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
                }
            )
            container.addView(
                TextView(this).apply {
                    text = getString(R.string.progress_game5_session_stats, session.averageTapCount, duration)
                    textSize = 15f
                    setTextColor(Color.parseColor("#E0F2F1"))
                }
            )
            val detail = session.tapCounts.mapIndexedNotNull { index, taps ->
                (fingerNames.getOrNull(index) ?: "Round ${index + 1}").let { "$it: ${taps.toLong()}" }
            }.joinToString("  ·  ")
            if (detail.isNotEmpty()) {
                container.addView(
                    TextView(this).apply {
                        text = detail
                        textSize = 14f
                        setTextColor(Color.parseColor("#B2DFDB"))
                    }
                )
            }
        }
    }
}
