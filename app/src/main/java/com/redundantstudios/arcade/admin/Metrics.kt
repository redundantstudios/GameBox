package com.redundantstudios.arcade.admin

import com.redundantstudios.arcade.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Dashboard models and the pure aggregation that turns daily rollups into the
 * numbers on screen.
 *
 * EVERYTHING IS ABOUT INSTALLATIONS. `install_id` is a random UUID with no link
 * to a person, an account or an advertising id, so these counts are anonymous
 * installations: one phone, one installation - and a reinstall or "clear data"
 * is a new one. Nothing here may be labelled "users".
 */
object Metrics {

    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    enum class Range(val days: Int, val labelRes: Int) {
        TODAY(1, R.string.analytics_range_today),
        D7(7, R.string.analytics_range_7),
        D30(30, R.string.analytics_range_30),
        D90(90, R.string.analytics_range_90);

        /** Inclusive yyyy-MM-dd bounds in UTC, matching the rollup's day key. */
        fun bounds(now: Long = System.currentTimeMillis()): Pair<String, String> {
            val end = dayKey(now)
            val start = dayKey(now - (days - 1) * 86_400_000L)
            return start to end
        }
    }

    fun dayKey(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = UTC
        return fmt.format(Date(epochMs))
    }

    /** Label for a yyyy-MM-dd key, e.g. "09 Dec". */
    fun shortDay(key: String): String = try {
        val parse = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = UTC }
        val date = parse.parse(key)
        val out = SimpleDateFormat("dd MMM", Locale.US).apply { timeZone = UTC }
        if (date != null) out.format(date) else key
    } catch (t: Throwable) {
        key
    }

    // ------------------------------------------------------------------ models

    data class GameDay(
        val starts: Int = 0,
        val endedInGame: Int = 0,
        val endedBack: Int = 0,
        val totalMs: Long = 0,
        val playersSum: Long = 0,
        val playersCount: Int = 0
    )

    data class RetentionDay(
        val d1: Int = 0,
        val d7: Int = 0,
        val d30: Int = 0,
        val cohort1: Int = 0,
        val cohort7: Int = 0,
        val cohort30: Int = 0
    )

    data class DailyMetrics(
        val day: String,
        val activeInstalls: Int = 0,
        val newInstalls: Int = 0,
        val returningInstalls: Int = 0,
        val sessions: Int = 0,
        val sessionMs: Long = 0,
        val homeViews: Int = 0,
        val modeViews: Int = 0,
        val gameStarts: Int = 0,
        val endedInGame: Int = 0,
        val endedBack: Int = 0,
        val unknownEnds: Int = 0,
        val games: Map<String, GameDay> = emptyMap(),
        val categories: Map<String, Int> = emptyMap(),
        val modes: Map<String, Int> = emptyMap(),
        val retention: RetentionDay = RetentionDay()
    )

    data class GameTotal(
        val gameId: String,
        val starts: Int,
        val endedInGame: Int,
        val endedBack: Int,
        val avgMs: Long,
        val avgPlayers: Double
    )

    data class Totals(
        val days: Int = 0,
        val avgActiveInstalls: Double = 0.0,
        val peakActiveInstalls: Int = 0,
        val newInstalls: Int = 0,
        val returningInstalls: Int = 0,
        val sessions: Int = 0,
        val gameStarts: Int = 0,
        val avgGamesPerSession: Double = 0.0,
        val avgSessionMs: Long = 0,
        val avgGameMs: Long = 0,
        val games: List<GameTotal> = emptyList(),
        val categories: List<Pair<String, Int>> = emptyList(),
        val endedInGame: Int = 0,
        val endedBack: Int = 0,
        val unknownEnds: Int = 0,
        val retention: RetentionDay = RetentionDay()
    )

    // -------------------------------------------------------------- aggregation

    fun totals(days: List<DailyMetrics>): Totals {
        if (days.isEmpty()) return Totals()

        val gameAgg = HashMap<String, MutableGame>()
        val catAgg = HashMap<String, Int>()
        var sessions = 0
        var sessionMs = 0L
        var starts = 0
        var newInstalls = 0
        var returning = 0
        var peak = 0
        var activeSum = 0
        var inGame = 0
        var back = 0
        var unknown = 0
        var playMs = 0L
        var ret = RetentionDay()

        for (day in days) {
            activeSum += day.activeInstalls
            peak = maxOf(peak, day.activeInstalls)
            newInstalls += day.newInstalls
            returning += day.returningInstalls
            sessions += day.sessions
            sessionMs += day.sessionMs
            starts += day.gameStarts
            inGame += day.endedInGame
            back += day.endedBack
            unknown += day.unknownEnds

            ret = RetentionDay(
                d1 = ret.d1 + day.retention.d1,
                d7 = ret.d7 + day.retention.d7,
                d30 = ret.d30 + day.retention.d30,
                cohort1 = ret.cohort1 + day.retention.cohort1,
                cohort7 = ret.cohort7 + day.retention.cohort7,
                cohort30 = ret.cohort30 + day.retention.cohort30
            )

            day.games.forEach { (id, g) ->
                val acc = gameAgg.getOrPut(id) { MutableGame() }
                acc.starts += g.starts
                acc.endedInGame += g.endedInGame
                acc.endedBack += g.endedBack
                acc.totalMs += g.totalMs
                acc.playersSum += g.playersSum
                acc.playersCount += g.playersCount
                playMs += g.totalMs
            }
            day.categories.forEach { (c, n) ->
                catAgg[c] = (catAgg[c] ?: 0) + n
            }
        }

        val games = gameAgg.map { (id, g) ->
            GameTotal(
                gameId = id,
                starts = g.starts,
                endedInGame = g.endedInGame,
                endedBack = g.endedBack,
                avgMs = if (g.starts > 0) g.totalMs / g.starts else 0,
                avgPlayers = if (g.playersCount > 0) g.playersSum.toDouble() / g.playersCount else 0.0
            )
        }.sortedWith(compareByDescending<GameTotal> { it.starts }.thenBy { it.gameId })

        return Totals(
            days = days.size,
            avgActiveInstalls = activeSum.toDouble() / days.size,
            peakActiveInstalls = peak,
            newInstalls = newInstalls,
            returningInstalls = returning,
            sessions = sessions,
            gameStarts = starts,
            avgGamesPerSession = if (sessions > 0) starts.toDouble() / sessions else 0.0,
            avgSessionMs = if (sessions > 0) sessionMs / sessions else 0,
            avgGameMs = if (starts > 0) playMs / starts else 0,
            games = games,
            categories = catAgg.entries.map { it.key to it.value }
                .sortedByDescending { it.second },
            endedInGame = inGame,
            endedBack = back,
            unknownEnds = unknown,
            retention = ret
        )
    }

    /** Percentage, or null when the cohort is empty (rendered as "—"). */
    fun percent(part: Int, whole: Int): String =
        if (whole <= 0) "—" else "${(part * 100.0 / whole).roundToInt()}%"

    private fun Double.roundToInt(): Int = Math.round(this).toInt()

    private class MutableGame {
        var starts = 0
        var endedInGame = 0
        var endedBack = 0
        var totalMs = 0L
        var playersSum = 0L
        var playersCount = 0
    }

    // ------------------------------------------------------------------- format

    fun duration(ms: Long): String {
        if (ms <= 0) return "—"
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }

    fun oneDecimal(value: Double): String =
        if (value <= 0.0) "—" else String.format(Locale.US, "%.1f", value)
}
