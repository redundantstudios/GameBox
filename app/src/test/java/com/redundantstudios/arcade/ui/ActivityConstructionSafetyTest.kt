package com.redundantstudios.arcade.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the Play Console crash from release 1.5.2 / versionCode 9:
 *
 *   NullPointerException: Attempt to invoke virtual method
 *   'android.content.res.Resources android.content.Context.getResources()'
 *   on a null object reference
 *     at androidx.appcompat.app.AppCompatActivity.getResources()
 *     at android.app.Activity.setRequestedOrientation()
 *     at com.redundantstudios.arcade.ui.ModeActivity.<init>(ModeActivity.kt:30)
 *
 * The constructor runs before the framework attaches a base context, so ANY
 * Activity API that reaches Context (getResources, getString, findViewById,
 * getSystemService, requestedOrientation, ...) crashes in an `init {}` block or
 * a property initializer. This is a source-level check on purpose: it costs a
 * second, needs no device, and fails the build the moment that pattern returns.
 */
class ActivityConstructionSafetyTest {

    private fun sourceFile(relative: String): File {
        val candidates = listOf(File(relative), File("app/$relative"))
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot locate $relative (working dir: ${File(".").absolutePath})")
    }

    @Test
    fun modeActivityDoesNotTouchContextBeforeOnCreate() {
        val source = sourceFile(
            "src/main/java/com/redundantstudios/arcade/ui/ModeActivity.kt"
        ).readText()

        // Everything the compiler turns into constructor bytecode: class
        // header, init blocks and property initializers.
        val construction = source.substringBefore("override fun onCreate")

        val forbidden = listOf(
            "requestedOrientation",
            "getResources(",
            "resources.",
            "getString(",
            "findViewById",
            "getSystemService",
            "supportFragmentManager"
        )
        for (token in forbidden) {
            assertFalse(
                "ModeActivity construction must not touch $token before onCreate() " +
                    "(this is the 1.5.2/9 Context.getResources() NPE).",
                construction.contains(token)
            )
        }

        val onCreate = source.substringAfter("override fun onCreate")
        assertTrue(
            "ModeActivity must still request portrait after super.onCreate().",
            onCreate.contains("requestedOrientation")
        )
        assertTrue(
            "requestedOrientation must be set inside onCreate, not in an init block.",
            onCreate.indexOf("requestedOrientation") < onCreate.indexOf("setContentView")
        )
    }
}
