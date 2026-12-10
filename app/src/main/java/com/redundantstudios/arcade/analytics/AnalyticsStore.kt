package com.redundantstudios.arcade.analytics

import android.content.Context
import java.util.UUID

/**
 * Local analytics state: the anonymous installation id and the bookkeeping the
 * session tracker needs to survive a process death.
 *
 * DELIBERATELY A SEPARATE PREFS FILE. `SettingsManager` owns the player's
 * preferences and its keys are read by games through the bridge; nothing here
 * belongs in that file, and touching it would risk a settings regression for a
 * telemetry feature.
 *
 * install_id is a random UUID with no relationship to the device, the account
 * or the advertising id. Clearing app data or reinstalling produces a new id -
 * which is exactly why the dashboard calls its counts INSTALLATIONS, never
 * "users".
 */
internal object AnalyticsStore {

    private const val PREFS = "analytics_state"

    private const val KEY_INSTALL_ID = "install_id"
    private const val KEY_OPTOUT = "opt_out"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_SESSION_START_WALL = "session_start_wall"
    private const val KEY_LAST_FOREGROUND = "last_foreground"
    private const val KEY_LAST_BACKGROUND = "last_background"
    private const val KEY_SESSION_GAMES = "session_games"
    private const val KEY_SESSION_MODE_VIEWS = "session_mode_views"
    private const val KEY_FIRST_SEEN_DAY = "first_seen_day"

    /** Sessions stay open across a short interruption (a call, a notification). */
    const val SESSION_GAP_MS = 5 * 60 * 1000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The installation id, created on first use.
     *
     * Written with commit() rather than apply(): two events fired back to back
     * on a fresh install used to be able to race two different ids into the
     * file, and the second one won.
     */
    fun installId(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_INSTALL_ID, null)?.let { return it }
        val id = UUID.randomUUID().toString()
        p.edit().putString(KEY_INSTALL_ID, id).commit()
        return id
    }

    /**
     * Reserved for a future "share anonymous usage data" switch. Default is
     * opt-in, matching the Play Data Safety declaration; nothing in the UI
     * toggles it yet, so it is always false today.
     */
    fun isOptedOut(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OPTOUT, false)

    fun setOptedOut(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_OPTOUT, value).apply()
    }

    fun sessionId(context: Context): String? = prefs(context).getString(KEY_SESSION_ID, null)

    fun sessionStartWall(context: Context): Long =
        prefs(context).getLong(KEY_SESSION_START_WALL, 0L)

    fun lastForeground(context: Context): Long =
        prefs(context).getLong(KEY_LAST_FOREGROUND, 0L)

    fun lastBackground(context: Context): Long =
        prefs(context).getLong(KEY_LAST_BACKGROUND, 0L)

    fun sessionGames(context: Context): Int = prefs(context).getInt(KEY_SESSION_GAMES, 0)

    fun sessionModeViews(context: Context): Int =
        prefs(context).getInt(KEY_SESSION_MODE_VIEWS, 0)

    fun openSession(context: Context, sessionId: String, wallNow: Long) {
        prefs(context).edit()
            .putString(KEY_SESSION_ID, sessionId)
            .putLong(KEY_SESSION_START_WALL, wallNow)
            .putInt(KEY_SESSION_GAMES, 0)
            .putInt(KEY_SESSION_MODE_VIEWS, 0)
            .apply()
    }

    fun closeSession(context: Context) {
        prefs(context).edit().remove(KEY_SESSION_ID).apply()
    }

    fun markForeground(context: Context, wallNow: Long) {
        prefs(context).edit().putLong(KEY_LAST_FOREGROUND, wallNow).apply()
    }

    fun markBackground(context: Context, wallNow: Long) {
        prefs(context).edit().putLong(KEY_LAST_BACKGROUND, wallNow).apply()
    }

    fun bumpGames(context: Context) {
        val p = prefs(context)
        p.edit().putInt(KEY_SESSION_GAMES, p.getInt(KEY_SESSION_GAMES, 0) + 1).apply()
    }

    fun bumpModeViews(context: Context) {
        val p = prefs(context)
        p.edit().putInt(KEY_SESSION_MODE_VIEWS, p.getInt(KEY_SESSION_MODE_VIEWS, 0) + 1).apply()
    }

    /**
     * The first calendar day this installation was ever seen, so the backend
     * can build retention cohorts without a per-install document read.
     * Format: yyyy-MM-dd (UTC, matching the rollup).
     */
    fun firstSeenDay(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_FIRST_SEEN_DAY, null)?.let { return it }
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(java.util.Date())
        p.edit().putString(KEY_FIRST_SEEN_DAY, day).commit()
        return day
    }
}
