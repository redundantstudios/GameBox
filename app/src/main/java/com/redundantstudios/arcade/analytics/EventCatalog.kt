package com.redundantstudios.arcade.analytics

import com.redundantstudios.arcade.model.GameManifest
import com.redundantstudios.arcade.ui.ModeActivity

/**
 * The complete, closed list of gameplay events this build may emit.
 *
 * PHASE 1 ONLY. There is deliberately no `run_complete` / `won` / `completed`
 * event here: GameBox games do not report the result of a run yet, so the
 * analytics must not pretend to know it. Phase 6 adds that signal (a per-game
 * JS hook) and only then does a completion metric exist.
 *
 * Nothing outside this object is allowed to invent an event name. The ingest
 * function rejects anything it does not recognise, so a typo here shows up as a
 * rejected batch in `meta/pipeline` instead of silently polluting the metrics.
 */
object EventCatalog {

    /** Bumped only when the payload shape changes; the server gates on it. */
    const val SCHEMA_VERSION = 1

    // Session / navigation
    const val SESSION_START = "session_start"
    const val SESSION_END = "session_end"
    const val HOME_VIEW = "home_view"
    const val MODE_VIEW = "mode_view"

    // Gameplay
    const val GAME_START = "game_start"
    const val GAME_END = "game_end"

    /**
     * How a run finished, from the shell's point of view.
     *
     * NONE of these claim the player won, lost or completed anything. A run is
     * only "completed" when the GAME says so, and no game says so in phase 1.
     * [UNKNOWN] is assigned server-side when no end event ever arrives (process
     * kill, force-stop, reboot): it is an absence of data, not a verdict.
     */
    enum class EndReason(val wire: String) {
        /** Left through the game's own exit menu (NativeBridge.exitGame). */
        IN_GAME_MENU("in_game_menu"),

        /** Left through the shell's back handling / activity teardown. */
        BACK("back"),

        /** No end event reached the backend within the closure window. */
        UNKNOWN("unknown")
    }

    /**
     * Category buckets shown on the dashboard.
     *
     * Derived HERE from the game's own manifest, never sent by a game, so the
     * bucket stays correct when a game changes its player range. Party games
     * are a curated set in the shell (ModeActivity.PARTY_GAME_IDS) and win over
     * the player count: Reaction Royale seats 2-10 but is a party game.
     */
    fun categoryOf(game: GameManifest?): String {
        if (game == null) return "unknown"
        if (game.id in ModeActivity.PARTY_GAME_IDS) return "party"
        return when {
            game.maxPlayers <= 1 -> "1p"
            game.maxPlayers == 2 -> "2p"
            game.maxPlayers == 3 -> "3p"
            game.maxPlayers == 4 -> "4p"
            else -> "5p"
        }
    }
}
