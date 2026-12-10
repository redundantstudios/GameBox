package com.redundantstudios.arcade.analytics

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import java.util.UUID

/**
 * Session boundaries, without timers and without battery cost.
 *
 * A session starts when the app comes to the foreground. It is NOT closed the
 * moment the app is backgrounded - that would split one sitting into two every
 * time a player answered a notification. Instead the previous session is
 * closed LAZILY on the next foreground if the gap exceeded
 * [AnalyticsStore.SESSION_GAP_MS]; a shorter gap continues the same session.
 *
 * That also makes process death free: whatever was left open is closed on the
 * next launch with the timestamp that was written to prefs at background time.
 * No AlarmManager, no periodic worker, no wake-ups.
 */
internal object AnalyticsSession {

    private const val TAG = "AnalyticsSession"

    private var installed = false
    private var started = 0

    /**
     * Registers the app-wide foreground/background detection ONCE per process.
     * The count of started activities is the same signal ShellApp uses for the
     * ad clock: a transition between two of our own screens dips to zero for
     * milliseconds, so the background is only confirmed after a short delay.
     */
    fun installLifecycle(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext as? Application ?: return
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var awayCheck: Runnable? = null

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started++
                if (started != 1) return
                awayCheck?.let { main.removeCallbacks(it) }
                awayCheck = null
                AnalyticsRecorder.appForeground(activity.applicationContext)
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started != 0) return
                val check = Runnable {
                    awayCheck = null
                    if (started == 0) {
                        AnalyticsRecorder.appBackground(activity.applicationContext)
                    }
                }
                awayCheck = check
                main.postDelayed(check, 800)
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    fun onForeground(context: Context) {
        val now = System.currentTimeMillis()
        val openSession = AnalyticsStore.sessionId(context)

        if (openSession != null) {
            val lastBackground = AnalyticsStore.lastBackground(context)
            val lastForeground = AnalyticsStore.lastForeground(context)
            val reference = if (lastBackground > 0) lastBackground else lastForeground
            val gap = if (reference > 0) now - reference else Long.MAX_VALUE

            if (gap > AnalyticsStore.SESSION_GAP_MS) {
                closeSession(context, openSession, endWall = reference)
                startSession(context, now)
            }
            // else: same sitting resumed - the session stays open.
        } else {
            startSession(context, now)
        }

        AnalyticsStore.markForeground(context, now)
    }

    fun onBackground(context: Context) {
        AnalyticsStore.markBackground(context, System.currentTimeMillis())
    }

    fun onGamePlayed(context: Context) = AnalyticsStore.bumpGames(context)

    fun onModeViewed(context: Context, isHome: Boolean) {
        // Home is not a mode page; only real mode pages count toward
        // "screens browsed this session".
        if (!isHome) AnalyticsStore.bumpModeViews(context)
    }

    private fun startSession(context: Context, wallNow: Long) {
        val id = UUID.randomUUID().toString()
        AnalyticsStore.openSession(context, id, wallNow)
        AnalyticsRecorder.emit(context, EventCatalog.SESSION_START) {
            it.put("from_cold_start", AnalyticsStore.lastForeground(context) == 0L)
        }
    }

    private fun closeSession(context: Context, sessionId: String, endWall: Long) {
        try {
            val start = AnalyticsStore.sessionStartWall(context)
            val duration = (endWall - start).coerceAtLeast(0L)
            AnalyticsRecorder.emit(context, EventCatalog.SESSION_END) {
                it.put("duration_ms", duration)
                it.put("games_played", AnalyticsStore.sessionGames(context))
                it.put("mode_views", AnalyticsStore.sessionModeViews(context))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "session close failed: ${t.message}")
        } finally {
            AnalyticsStore.closeSession(context)
        }
    }
}
