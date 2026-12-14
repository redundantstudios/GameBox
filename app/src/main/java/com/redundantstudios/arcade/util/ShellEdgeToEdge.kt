package com.redundantstudios.arcade.util

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.view.Window
import androidx.core.view.WindowCompat

/**
 * The non-deprecated half of edge-to-edge.
 *
 * WHY THIS EXISTS. The obvious opt-in, `androidx.activity.enableEdgeToEdge()`,
 * is a thin wrapper whose per-API implementations call the now-deprecated
 * `Window.setStatusBarColor` / `Window.setNavigationBarColor` on every version
 * (verified by tracing the release DEX: all five invocations came from
 * `androidx.activity.EdgeToEdgeApi23/26/35`). Play's "deprecated edge-to-edge
 * APIs" recommendation is about exactly those calls, and no activity version
 * removes them - 1.13.0 and 1.14.0-alpha03 both still contain them.
 *
 * What is left once the colour setters are dropped is one genuine window flag
 * plus the icon colour:
 *
 *   1. The window has to span the whole display instead of being inset by the
 *      system bars. `WindowCompat` picks the right platform call per API level
 *      and needs no colour argument at all (API 30+:
 *      Window.setDecorFitsSystemWindows(false); API < 30: decorView
 *      LAYOUT_* system UI flags).
 *
 *   2. The system-bar ICONS have to contrast with the app's own background,
 *      which is a palette decision, not a system one. This is read from the
 *      activity's RESOURCES, i.e. the theme the user actually picked - not from
 *      the system night setting. On a phone whose system is dark while the app
 *      is set to Light, letting the platform decide leaves white icons on the
 *      cream shell.
 *
 * The bar COLOURS themselves are resource values on `Theme.Shell`
 * (`statusBarColor`, `navigationBarColor`): they colour the bars on Android
 * 7.1-14 and are ignored on Android 15+, where edge-to-edge is enforced and the
 * platform makes the bars transparent by policy.
 *
 * This must run AFTER `super.onCreate()`: touching the window before it forces
 * the decor to be created with the system configuration, before AppCompat has
 * applied the app's chosen theme.
 */
object ShellEdgeToEdge {

    fun applyTo(activity: Activity) {
        applyTo(activity.window)
        applyIconAppearance(activity)
    }

    fun applyTo(window: Window) {
        try {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        } catch (_: Throwable) {
            // A cosmetic window flag must never take a screen down.
        }
    }

    /**
     * Dark or light status/navigation bar icons, following the APP theme.
     *
     * `WindowInsetsControllerCompat` is the current, non-deprecated way to say
     * this; on API 30+ it maps straight onto WindowInsetsController, and below
     * that it sets the same SystemUiVisibility bit the platform has always
     * used.
     */
    private fun applyIconAppearance(activity: Activity) {
        try {
            val night =
                (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.isAppearanceLightStatusBars = !night
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                // Dark navigation-bar icons exist from Android 8.1 (API 27).
                controller.isAppearanceLightNavigationBars = !night
            }
        } catch (_: Throwable) {
            // Icon colour is cosmetic; never let it break a screen.
        }
    }
}
