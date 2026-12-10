package com.redundantstudios.arcade.updates

import android.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import com.redundantstudios.arcade.BuildConfig
import com.redundantstudios.arcade.R
import com.redundantstudios.arcade.notifications.ArcadeNotifier
import com.redundantstudios.arcade.util.SettingsManager

/**
 * The post-update conversation, and only that.
 *
 * The old optional "an update is available, ask later" dialog is gone: an
 * available update is now enforced by [UpdateGate] before Home exists. What
 * remains here is the one message the gate must not swallow - "the update
 * finished, the app restarted" - shown once per upgrade.
 *
 * Play restarts the app after installing, so there is no callback to hook.
 * The only reliable signal is the versionCode this process is running being
 * newer than the one we last stamped. A null last-seen value means a fresh
 * install, which must never be treated as an upgrade.
 */
class UpdateCoordinator(private val activity: FragmentActivity) {

    /** Call once, after Home is actually visible. */
    fun onHomeReady() {
        maybeShowCompleted()
    }

    private fun maybeShowCompleted() {
        val seen = SettingsManager.lastSeenVersion
        val running = BuildConfig.VERSION_CODE

        if (seen == null) {
            // First launch of this install. Stamp it; nothing to celebrate.
            SettingsManager.lastSeenVersion = running
            return
        }

        if (running <= seen) {
            // Ordinary launch, or we already stamped this version.
            SettingsManager.lastSeenVersion = running
            return
        }

        // Genuine upgrade.
        SettingsManager.lastSeenVersion = running
        if (SettingsManager.updateCompletedShown) return
        // Do not burn the one-shot on a screen that is already going away: the
        // dialog would throw BadTokenException and the player would never see it.
        if (!canShowDialogs()) return
        SettingsManager.updateCompletedShown = true

        AlertDialog.Builder(activity)
            .setTitle(R.string.update_done_title)
            .setMessage(R.string.update_done_body)
            .setPositiveButton(R.string.update_done_action) { _, _ ->
                ArcadeNotifier.postUpdateComplete(activity)
            }
            .setNegativeButton(R.string.not_now, null)
            /* Only the on-screen buttons may close this. A stray tap on the dim
               area outside the panel (or the system back gesture) used to
               dismiss the update conversation before the player had read it. */
            .setCancelable(false)
            .show()
    }

    /**
     * A dialog may only be attached to a live activity. The version check is
     * synchronous today, but keeping the guard means a future async path
     * cannot throw [android.view.WindowManager.BadTokenException].
     */
    private fun canShowDialogs(): Boolean =
        !activity.isFinishing && !activity.isDestroyed
}
