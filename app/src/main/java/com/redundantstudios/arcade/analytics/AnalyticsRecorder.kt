package com.redundantstudios.arcade.analytics

import android.content.Context
import android.util.Log
import com.redundantstudios.arcade.BuildConfig
import com.redundantstudios.arcade.model.GameManifest
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * The single entry point for gameplay telemetry.
 *
 * Every method is fire-and-forget, cheap and exception-proof: an analytics bug
 * must never surface in a game, block a frame, or stop the app from starting.
 *
 * WHAT IS NOT HERE
 * No crash or ANR reporting. Android Vitals is the authoritative source for
 * those and mixing them into this pipeline would create a second, worse truth.
 * No completion/win/lose events: games do not report run results yet.
 */
object AnalyticsRecorder {

    private const val TAG = "Analytics"

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        try {
            AnalyticsStore.installId(context)
            AnalyticsStore.firstSeenDay(context)
            AnalyticsSession.installLifecycle(context)
            UploadScheduler.schedule(context)
        } catch (t: Throwable) {
            Log.w(TAG, "init failed: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- sessions

    fun appForeground(context: Context) {
        try {
            AnalyticsSession.onForeground(context)
        } catch (t: Throwable) {
            Log.w(TAG, "foreground failed: ${t.message}")
        }
    }

    fun appBackground(context: Context) {
        try {
            AnalyticsSession.onBackground(context)
            UploadScheduler.schedule(context)
        } catch (t: Throwable) {
            Log.w(TAG, "background failed: ${t.message}")
        }
    }

    // --------------------------------------------------------------- screens

    fun homeShown(context: Context, gameCount: Int) {
        AnalyticsSession.onModeViewed(context, isHome = true)
        emit(context, EventCatalog.HOME_VIEW) { it.put("game_count", gameCount) }
    }

    /**
     * @param mode one of all | 1p | 2p | 3p | 4p | 5p | party - the page the
     * player actually opened, not the game's own bucket.
     */
    fun modeShown(context: Context, mode: String, gameCount: Int) {
        AnalyticsSession.onModeViewed(context, isHome = false)
        emit(context, EventCatalog.MODE_VIEW) {
            it.put("mode", mode)
            it.put("game_count", gameCount)
        }
    }

    // --------------------------------------------------------------- gameplay

    fun gameStarted(
        context: Context,
        game: GameManifest?,
        gameId: String,
        mode: String?,
        players: Int,
        source: String,
        runIndex: Int,
        launchId: String
    ) {
        AnalyticsSession.onGamePlayed(context)
        emit(context, EventCatalog.GAME_START) {
            it.put("launch_id", launchId)
            it.put("game_id", gameId)
            it.put("category", EventCatalog.categoryOf(game))
            it.put("mode", mode ?: "menu")
            it.put("players", players)
            it.put("ai_support", game?.aiSupport ?: "unknown")
            it.put("orientation", game?.orientation ?: "portrait")
            it.put("source", source)
            it.put("run_index", runIndex)
        }
    }

    /** Emitted exactly once per run - see GameActivity.endRun(). */
    fun gameEnded(
        context: Context,
        launchId: String,
        gameId: String,
        category: String,
        runIndex: Int,
        durationMs: Long,
        reason: EventCatalog.EndReason
    ) {
        emit(context, EventCatalog.GAME_END) {
            it.put("launch_id", launchId)
            it.put("game_id", gameId)
            it.put("category", category)
            it.put("run_index", runIndex)
            it.put("duration_ms", durationMs)
            it.put("end_reason", reason.wire)
        }
    }

    // ---------------------------------------------------------------- internal

    internal fun emit(
        context: Context,
        name: String,
        fill: (JSONObject) -> Unit = {}
    ) {
        try {
            if (AnalyticsStore.isOptedOut(context)) return
            val payload = JSONObject()
            payload.put("event_id", UUID.randomUUID().toString())
            payload.put("name", name)
            payload.put("install_id", AnalyticsStore.installId(context))
            payload.put("session_id", AnalyticsStore.sessionId(context) ?: "none")
            payload.put("ts_client", System.currentTimeMillis())
            payload.put("app_version", BuildConfig.VERSION_NAME)
            payload.put("version_code", BuildConfig.VERSION_CODE)
            payload.put("api_level", android.os.Build.VERSION.SDK_INT)
            payload.put("device_class", deviceClass(context))
            payload.put("locale", Locale.getDefault().toString())
            payload.put("schema_v", EventCatalog.SCHEMA_VERSION)
            fill(payload)

            val pending = EventQueue.append(context, payload.toString())
            if (pending <= 0) {
                // -1 means the disk write failed; the event is gone.
                Log.w(TAG, "append failed; event dropped (name=$name)")
                return
            }
            Log.i(TAG, "event queued name=$name pending=$pending")
            // Every queued event asks for an upload. The scheduler coalesces
            // into the single unique "analytics-upload" work, so this cannot
            // stack workers - and a queue of 1-19 events is no longer stranded
            // until the user happens to background the app.
            UploadScheduler.schedule(context)
        } catch (t: Throwable) {
            Log.w(TAG, "emit($name) failed: ${t.message}")
        }
    }

    private fun deviceClass(context: Context): String {
        val widthDp = context.resources.configuration.screenWidthDp
        return when {
            widthDp < 360 -> "small"
            widthDp < 600 -> "normal"
            else -> "large"
        }
    }
}
