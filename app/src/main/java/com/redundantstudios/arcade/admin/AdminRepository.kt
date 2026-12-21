package com.redundantstudios.arcade.admin

import android.content.Context
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.redundantstudios.arcade.BuildConfig
import com.redundantstudios.arcade.R
import com.redundantstudios.arcade.analytics.AnalyticsBackend
import com.redundantstudios.arcade.analytics.EventCatalog
import org.json.JSONObject
import java.io.File

/**
 * Where the dashboard's numbers come from.
 *
 * CLOUD (normal path): pre-aggregated daily rows served by the Cloudflare
 * Worker (`GET /v1/metrics`), which builds them from D1 on a cron. The dashboard
 * receives one small JSON document per day - at most 90 - and never touches raw
 * events, which is what keeps the free tier comfortable.
 *
 * LOCAL (debug only, when no backend is configured): this device's own outbox
 * is aggregated with the same rules. It exists so the screen can be built and
 * tested before the cloud exists; it is compiled out of release builds and is
 * labelled on screen as device-only.
 */
object AdminRepository {

    private const val TAG = "AdminRepository"

    sealed class Load {
        data class Ok(
            val days: List<Metrics.DailyMetrics>,
            val totals: Metrics.Totals,
            val localOnly: Boolean
        ) : Load()

        data class Error(val message: String) : Load()
    }

    /**
     * BLOCKING - always call from a background executor. Kept non-suspending on
     * purpose: the dashboard needs it once per filter change, and the app has no
     * coroutine scope of its own to hang it off.
     */
    fun load(context: Context, range: Metrics.Range): Load {
        if (!AnalyticsBackend.isConfigured(context)) {
            return if (BuildConfig.DEBUG) localLoad(context, range)
            else Load.Error("Analytics backend is not configured.")
        }
        return try {
            if (FirebaseAuth.getInstance().currentUser == null) {
                return Load.Error("Not signed in.")
            }
            val (from, to) = range.bounds()
            AnalyticsBackend.refreshRollups(context)
            val days = AnalyticsBackend.fetchMetrics(context, from, to).mapNotNull { parseDay(it) }
            Load.Ok(days, Metrics.totals(days), localOnly = false)
        } catch (t: Throwable) {
            Log.w(TAG, "cloud load failed: ${t.message}")
            val message = when {
                t is AnalyticsBackend.NotAuthorizedException ->
                    context.getString(R.string.analytics_error_auth)
                AnalyticsBackend.isNetworkError(t) ->
                    context.getString(R.string.analytics_error_offline)
                else -> context.getString(R.string.analytics_error_generic)
            }
            Load.Error(message)
        }
    }

    // ------------------------------------------------------------ cloud parsing

    /**
     * Parses one rollup row. The field names are part of the contract with
     * backend/cloudflare/src/rollup.js - change both together.
     */
    private fun parseDay(doc: JSONObject): Metrics.DailyMetrics? {
        val day = doc.optString("day")
        if (day.isBlank()) return null

        val games = HashMap<String, Metrics.GameDay>()
        doc.optJSONObject("games")?.let { raw ->
            for (key in raw.keys()) {
                val g = raw.optJSONObject(key) ?: continue
                games[key] = Metrics.GameDay(
                    starts = g.optInt("starts"),
                    endedInGame = g.optInt("endedInGame"),
                    endedBack = g.optInt("endedBack"),
                    totalMs = g.optLong("totalMs"),
                    playersSum = g.optLong("playersSum"),
                    playersCount = g.optInt("playersCount")
                )
            }
        }

        fun counters(name: String): HashMap<String, Int> {
            val out = HashMap<String, Int>()
            doc.optJSONObject(name)?.let { raw ->
                for (key in raw.keys()) out[key] = raw.optInt(key)
            }
            return out
        }

        val retRaw = doc.optJSONObject("retention")
        val retention = Metrics.RetentionDay(
            d1 = retRaw?.optInt("d1") ?: 0,
            d7 = retRaw?.optInt("d7") ?: 0,
            d30 = retRaw?.optInt("d30") ?: 0,
            cohort1 = retRaw?.optInt("cohort1") ?: 0,
            cohort7 = retRaw?.optInt("cohort7") ?: 0,
            cohort30 = retRaw?.optInt("cohort30") ?: 0
        )

        return Metrics.DailyMetrics(
            day = day,
            activeInstalls = doc.optInt("activeInstalls"),
            newInstalls = doc.optInt("newInstalls"),
            returningInstalls = doc.optInt("returningInstalls"),
            sessions = doc.optInt("sessions"),
            sessionMs = doc.optLong("sessionMs"),
            homeViews = doc.optInt("homeViews"),
            modeViews = doc.optInt("modeViews"),
            gameStarts = doc.optInt("gameStarts"),
            endedInGame = doc.optInt("endedInGame"),
            endedBack = doc.optInt("endedBack"),
            unknownEnds = doc.optInt("unknownEnds"),
            games = games,
            categories = counters("categories"),
            modes = counters("modes"),
            retention = retention
        )
    }

    // ----------------------------------------------------------- local (debug)

    private fun localLoad(context: Context, range: Metrics.Range): Load {
        val events = try {
            val f = File(File(context.applicationContext.filesDir, "analytics"), "events.ndjson")
            if (!f.exists()) emptyList()
            else f.readLines().mapNotNull {
                try {
                    JSONObject(it)
                } catch (t: Throwable) {
                    null
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "local read failed: ${t.message}")
            emptyList()
        }

        val days = LocalAggregator.aggregate(events)
        val (from, to) = range.bounds()
        val filtered = days.filter { it.day in from..to }.sortedBy { it.day }
        return Load.Ok(filtered, Metrics.totals(filtered), localOnly = true)
    }

    /**
     * Aggregates raw events with the same rules the Cloud Function uses, so the
     * screen behaves identically with and without a backend.
     */
    private object LocalAggregator {

        fun aggregate(events: List<JSONObject>): List<Metrics.DailyMetrics> {
            // install -> (firstDay, activeDays)
            val firstDay = HashMap<String, String>()
            val activeDays = HashMap<String, MutableSet<String>>()

            val byDay = LinkedHashMap<String, MutableDay>()

            for (e in events) {
                val name = e.optString("name")
                val install = e.optString("install_id")
                val ts = e.optLong("ts_client", 0L)
                if (ts <= 0L) continue
                val day = Metrics.dayKey(ts)
                if (install.isNotBlank()) {
                    activeDays.getOrPut(install) { HashSet() }.add(day)
                    if (firstDay[install] == null || day < firstDay.getValue(install)) {
                        firstDay[install] = day
                    }
                }
                val d = byDay.getOrPut(day) { MutableDay(day) }

                when (name) {
                    EventCatalog.SESSION_START -> d.sessions++
                    EventCatalog.SESSION_END -> d.sessionMs += e.optLong("duration_ms", 0L)
                    EventCatalog.HOME_VIEW -> d.homeViews++
                    EventCatalog.MODE_VIEW -> d.modeViews++
                    EventCatalog.GAME_START -> {
                        d.gameStarts++
                        val id = e.optString("game_id", "unknown")
                        val g = d.games.getOrPut(id) { MutableGame() }
                        g.starts++
                        g.playersSum += e.optInt("players", 0)
                        g.playersCount++
                        val cat = e.optString("category", "unknown")
                        d.categories[cat] = (d.categories[cat] ?: 0) + 1
                        val mode = e.optString("mode", "menu")
                        d.modes[mode] = (d.modes[mode] ?: 0) + 1
                    }
                    EventCatalog.GAME_END -> {
                        val id = e.optString("game_id", "unknown")
                        val g = d.games.getOrPut(id) { MutableGame() }
                        g.totalMs += e.optLong("duration_ms", 0L)
                        when (e.optString("end_reason")) {
                            EventCatalog.EndReason.IN_GAME_MENU.wire -> {
                                g.endedInGame++
                                d.endedInGame++
                            }
                            EventCatalog.EndReason.BACK.wire -> {
                                g.endedBack++
                                d.endedBack++
                            }
                        }
                    }
                }
            }

            // Distinct installations per day + new/returning.
            for (d in byDay.values) {
                val installs = activeDays.entries.filter { d.day in it.value }.map { it.key }
                d.activeInstalls = installs.size
                d.newInstalls = installs.count { firstDay[it] == d.day }
                d.returningInstalls = d.activeInstalls - d.newInstalls
            }

            // Retention: cohorts by first-seen day, returns exactly N days later.
            for (d in byDay.values) {
                val target1 = Metrics.dayKey(
                    parseDay(d.day).let { it - 1 * 86_400_000L }
                )
                val target7 = Metrics.dayKey(parseDay(d.day).let { it - 7 * 86_400_000L })
                val target30 = Metrics.dayKey(parseDay(d.day).let { it - 30 * 86_400_000L })

                val cohort1 = firstDay.count { it.value == target1 }
                val cohort7 = firstDay.count { it.value == target7 }
                val cohort30 = firstDay.count { it.value == target30 }

                d.retention = Metrics.RetentionDay(
                    d1 = activeDays.count { it.value.contains(d.day) && firstDay[it.key] == target1 },
                    d7 = activeDays.count { it.value.contains(d.day) && firstDay[it.key] == target7 },
                    d30 = activeDays.count { it.value.contains(d.day) && firstDay[it.key] == target30 },
                    cohort1 = cohort1,
                    cohort7 = cohort7,
                    cohort30 = cohort30
                )
            }

            return byDay.values.sortedBy { it.day }.map { it.toModel() }
        }

        private fun parseDay(day: String): Long = try {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            fmt.parse(day)?.time ?: 0L
        } catch (t: Throwable) {
            0L
        }

        private class MutableGame {
            var starts = 0
            var endedInGame = 0
            var endedBack = 0
            var totalMs = 0L
            var playersSum = 0L
            var playersCount = 0
        }

        private class MutableDay(val day: String) {
            var activeInstalls = 0
            var newInstalls = 0
            var returningInstalls = 0
            var sessions = 0
            var sessionMs = 0L
            var homeViews = 0
            var modeViews = 0
            var gameStarts = 0
            var endedInGame = 0
            var endedBack = 0
            val games = HashMap<String, MutableGame>()
            val categories = HashMap<String, Int>()
            val modes = HashMap<String, Int>()
            var retention = Metrics.RetentionDay()

            fun toModel() = Metrics.DailyMetrics(
                day = day,
                activeInstalls = activeInstalls,
                newInstalls = newInstalls,
                returningInstalls = returningInstalls,
                sessions = sessions,
                sessionMs = sessionMs,
                homeViews = homeViews,
                modeViews = modeViews,
                gameStarts = gameStarts,
                endedInGame = endedInGame,
                endedBack = endedBack,
                // Absence, not an outcome: starts with no end row. Mirrors the
                // rollup function, so the local preview never disagrees with it.
                unknownEnds = (gameStarts - endedInGame - endedBack).coerceAtLeast(0),
                games = games.mapValues {
                    Metrics.GameDay(
                        starts = it.value.starts,
                        endedInGame = it.value.endedInGame,
                        endedBack = it.value.endedBack,
                        totalMs = it.value.totalMs,
                        playersSum = it.value.playersSum,
                        playersCount = it.value.playersCount
                    )
                },
                categories = categories,
                modes = modes,
                retention = retention
            )
        }
    }
}
