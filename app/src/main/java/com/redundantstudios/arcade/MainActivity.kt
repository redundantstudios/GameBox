package com.redundantstudios.arcade

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.ads.MobileAds
import com.redundantstudios.arcade.BuildConfig
import com.redundantstudios.arcade.ads.UMPConsentManager
import com.redundantstudios.arcade.audio.ShellAudio
import com.redundantstudios.arcade.model.GameManifest
import com.redundantstudios.arcade.model.GameMode
import com.redundantstudios.arcade.notifications.ArcadeNotifier
import com.redundantstudios.arcade.notifications.NotificationChannels
import com.redundantstudios.arcade.notifications.ReminderScheduler
import com.redundantstudios.arcade.ui.ResponsiveGrid
import com.redundantstudios.arcade.ui.ModeAdapter
import com.redundantstudios.arcade.ui.ModeActivity
import com.redundantstudios.arcade.ui.ShellTransition
import com.redundantstudios.arcade.ui.ThemedActivity
import com.redundantstudios.arcade.updates.UpdateCoordinator
import com.redundantstudios.arcade.updates.UpdateGate
import com.redundantstudios.arcade.util.ManifestParser
import com.redundantstudios.arcade.util.SettingsManager
import java.util.concurrent.Executors

class MainActivity : ThemedActivity() {

    /** The N-player grid stops here. See deriveModes. */
    private val MAX_N_PLAYER_TILE = 5

    private var allGames: List<GameManifest> = emptyList()
    private var updateCoordinator: UpdateCoordinator? = null
    private var updateGate: UpdateGate? = null

    /** Result launcher for the optional (FLEXIBLE) update flow. */
    private lateinit var flexibleUpdateLauncher:
        androidx.activity.result.ActivityResultLauncher<androidx.activity.result.IntentSenderRequest>

    /**
     * True only once the update gate has opened and Home has actually been
     * inflated. Every normal feature hangs off this: before it flips, there is
     * no game grid, no game launch, and no ad initialisation.
     */
    private var homeShown = false

    /**
     * An interrupted Play flow is resumed automatically, but only once per
     * launch. If Play keeps reporting "in progress" while refusing to start,
     * a retry loop must never spin the update dialog for ever.
     */
    private var autoResumeAttempted = false

    /**
     * Hidden entry state: taps on the Home footer, and whether this screen has
     * already reported `home_view` (once per Activity = once per session).
     */
    private var footerTaps = 0
    private var footerFirstTapAt = 0L
    private var homeViewReported = false

    /**
     * Scans the catalogue off the UI thread. Reading 31 game files on the main
     * thread - in onCreate AND on every onResume - was this app's biggest ANR
     * risk. One background thread is enough: scans are serialised and the
     * parser caches its result.
     */
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private var scanInFlight = false
    private var gamesLoaded = false


    /** Route pulled from a notification tap; consumed exactly once. */
    private var pendingRoute: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        /* THE UPDATE GATE OWNS THE FIRST FRAME.
           Home is deliberately not inflated yet: no tile, no game scan, no ad
           SDK. Until the gate opens there is nothing here to click, and no
           notification route is handled. */
        setContentView(R.layout.activity_update_gate)
        applyShellBackground()

        // Registers the update ActivityResult launchers, so they must be built
        // during onCreate rather than lazily. The flexible launcher backs the
        // skippable optional-update dialog; Play returns to it after the
        // download finishes and restarts the app itself.
        flexibleUpdateLauncher = registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()
        ) { }
        updateCoordinator = UpdateCoordinator(this)
        pendingRoute = intent?.getStringExtra(EXTRA_NOTIF_ROUTE)

        val gate = UpdateGate(this)
        updateGate = gate
        gate.start(readDebugUpdateOverride(intent)) { result ->
            onGateResult(result)
        }
    }

    /**
     * QA hook, debug builds only. Example:
     * `adb shell am start -n com.redundantstudios.arcade/.MainActivity
     *  --es update_override available`
     *
     * Accepted: mandatory (alias: available), optional, inprogress, error,
     * notplay. `optional` proves an ordinary release opens Home; `mandatory`
     * simulates a priority 4-5 release. Release builds ignore the extra (and
     * [UpdateGate] checks again on its side).
     */
    private fun readDebugUpdateOverride(intent: Intent?): String? =
        if (BuildConfig.DEBUG) intent?.getStringExtra(EXTRA_UPDATE_OVERRIDE) else null

    private fun onGateResult(result: UpdateGate.Result) {
        if (isFinishing || isDestroyed) return
        when (result) {
            UpdateGate.Result.Clear,
            UpdateGate.Result.NotFromPlay -> showHome()

            is UpdateGate.Result.Optional -> {
                // Ordinary release: Home opens as normal, and the skippable
                // "update ready" dialog follows it once per offered version.
                showHome()
                maybeOfferOptionalUpdate(result.offeredVersionCode)
            }

            is UpdateGate.Result.Required -> showUpdateRequired(result.resuming)
            UpdateGate.Result.Unreachable -> showCheckFailed()
        }
    }

    /**
     * An ordinary (priority < 4) release is on offer. Tell the player once per
     * offered versionCode, with a dialog they can dismiss and keep playing.
     * This is deliberately NOT the mandatory gate: no lock-out, no retries.
     */
    private fun maybeOfferOptionalUpdate(offeredVersionCode: Int) {
        if (offeredVersionCode <= 0) return
        if (SettingsManager.updatePromptedVersion == offeredVersionCode) return
        SettingsManager.updatePromptedVersion = offeredVersionCode

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(R.string.update_title)
            .setMessage(R.string.update_body)
            .setPositiveButton(R.string.update_now) { _, _ ->
                /* FLEXIBLE is the right type for an optional update: it
                   downloads while the player keeps playing, and Play restarts
                   the app to finish. Play owns the whole flow from here. */
                com.redundantstudios.arcade.updates.AppUpdate.startFlexible(this, flexibleUpdateLauncher)
            }
            .setNegativeButton(R.string.update_later, null)
            .setCancelable(true)
            .create()
        // A dialog may only attach to a live activity; a Home screen that is
        // already going away must not throw BadTokenException.
        if (!isFinishing && !isDestroyed) dialog.show()
    }

    /**
     * The gate opened: only now does Home exist and normal functionality begin.
     * Called once; later gate re-checks that report "up to date" arrive here
     * only after a manual Play Store install and are idempotent.
     */
    private fun showHome() {
        if (homeShown) return
        homeShown = true

        setContentView(R.layout.activity_main)
        applyShellBackground()

        NotificationChannels.ensure(this)
        ReminderScheduler.schedule(this)

        UMPConsentManager(this).gatherConsent {
            MobileAds.initialize(this) {}
        }

        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            ShellAudio.tap(this)
            ShellTransition.open(this)
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<View>(R.id.allGamesCard).setOnClickListener {
            ShellAudio.tap(this)
            ShellTransition.open(this)
            startActivity(
                Intent(this, ModeActivity::class.java).apply {
                    putExtra(ModeActivity.EXTRA_ALL_GAMES, true)
                }
            )
        }

        // "Got an idea?" card — opens the mail app with a pre-filled draft so
        // players can send us feature/game ideas straight from Home.
        findViewById<View>(R.id.ideaCard).setOnClickListener {
            ShellAudio.tap(this)
            val to = getString(R.string.idea_mail_to)
            val draft = Intent(Intent.ACTION_SENDTO).apply {
                data = android.net.Uri.parse("mailto:$to")
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.idea_mail_subject))
            }
            /* A device with no mail client at all has nothing to resolve
               `mailto:` to, and startActivity then throws
               ActivityNotFoundException - which is a crash on the Home screen.
               Say so instead. */
            try {
                startActivity(
                    Intent.createChooser(draft, getString(R.string.idea_card_title))
                )
            } catch (e: android.content.ActivityNotFoundException) {
                Log.w("MainActivity", "No app handles mailto: ${e.message}")
                android.widget.Toast
                    .makeText(this, getString(R.string.idea_no_mail_app), android.widget.Toast.LENGTH_LONG)
                    .show()
            }
        }

        val modeRecyclerView = findViewById<RecyclerView>(R.id.modeRecyclerView)
        modeRecyclerView.layoutManager = GridLayoutManager(this, 2)
    // Two columns on a phone, more once there is room for them.
    ResponsiveGrid.apply(modeRecyclerView)

        // Home is where a new app session begins, so the ad governor starts a
        // fresh session here. This FIRST visit is also recorded as session #1,
        // which is what suppresses interstitials for a brand-new user entirely.
        com.redundantstudios.arcade.ads.AdPolicy.onShellHomeShown(this)

        // Start with an empty adapter and fill it when the background scan
        // lands (see refreshGames). Blocking here to read every game file was
        // the cold-start ANR.
        modeRecyclerView.adapter = ModeAdapter(emptyList()) { mode ->
            if (mode.playerCount == GameMode.PARTY_TILE) {
                // Party category lives on the same games list, just filtered.
                ShellTransition.open(this)
                startActivity(
                    Intent(this, ModeActivity::class.java).apply {
                        putExtra(ModeActivity.EXTRA_PARTY, true)
                    }
                )
            } else {
                startModeActivity(mode)
            }
        }
        bindHome()
        refreshGames()

        // Notice a completed upgrade once Home exists. Doing it here rather
        // than in onResume means it cannot interrupt a game just left.
        /* Footer reads the real package version, not a hardcoded string. */
        findViewById<TextView>(R.id.footer)?.let {
            it.text = getString(R.string.footer_brand, BuildConfig.VERSION_NAME)
            wireHiddenEntry(it)
        }

        updateCoordinator?.onHomeReady()
    }

    /**
     * Play CONFIRMED a newer release: this screen is the whole app until the
     * update installs. There is no dismiss and no skip.
     */
    private fun showUpdateRequired(resuming: Boolean) {
        if (homeShown) return
        showGateGroup(GATE_REQUIRED)
        findViewById<View>(R.id.gateFooter)?.visibility = View.VISIBLE

        findViewById<View>(R.id.btnUpdateNow)?.setOnClickListener {
            launchUpdateFlow()
        }

        // Revealed only if Play refuses to open the in-app flow.
        hidePlayStoreFallback()
        findViewById<View>(R.id.btnOpenPlayStore)?.setOnClickListener {
            openPlayListing()
        }

        // Play was already downloading this update before the app was closed;
        // pick the flow straight back up instead of stacking a second dialog.
        // At most once per launch: a Play state that keeps saying "in progress"
        // while refusing to start must not spin a loop.
        if (resuming && !autoResumeAttempted) {
            autoResumeAttempted = true
            launchUpdateFlow()
        }
    }

    /**
     * Play could not be asked, and no update has been confirmed. This screen
     * never claims an update is mandatory; it only offers Retry.
     */
    private fun showCheckFailed() {
        if (homeShown) return
        showGateGroup(GATE_FAILED)
        findViewById<View>(R.id.gateFooter)?.visibility = View.GONE

        findViewById<View>(R.id.btnRetryCheck)?.setOnClickListener {
            setGateGroupChecking()
            updateGate?.retry()
        }
    }

    private fun setGateGroupChecking() {
        showGateGroup(GATE_CHECKING)
        findViewById<View>(R.id.gateFooter)?.visibility = View.GONE
    }

    private fun showGateGroup(group: Int) {
        findViewById<View>(R.id.gateCheckingGroup)?.visibility =
            if (group == GATE_CHECKING) View.VISIBLE else View.GONE
        findViewById<View>(R.id.gateRequiredGroup)?.visibility =
            if (group == GATE_REQUIRED) View.VISIBLE else View.GONE
        findViewById<View>(R.id.gateFailedGroup)?.visibility =
            if (group == GATE_FAILED) View.VISIBLE else View.GONE

        if (group != GATE_REQUIRED) {
            findViewById<View>(R.id.gateStatus)?.visibility = View.GONE
        }
    }

    private fun launchUpdateFlow() {
        val gate = updateGate ?: return
        setUpdateBusy(true)
        hidePlayStoreFallback()
        gate.updateNow(
            onFlowEnded = ended@{
                if (homeShown || isFinishing || isDestroyed) return@ended
                setUpdateBusy(false)
                showGateStatus(R.string.update_required_retry_hint)
            },
            onLaunchFailed = failed@{
                /* Play refused to open the flow at all - an account or device
                   state we cannot fix from here. Keep the gate closed, but give
                   the player a way out that is not "uninstall the app". */
                if (homeShown || isFinishing || isDestroyed) return@failed
                setUpdateBusy(false)
                showPlayStoreFallback()
            }
        )
    }

    private fun showPlayStoreFallback() {
        findViewById<View>(R.id.btnOpenPlayStore)?.visibility = View.VISIBLE
    }

    private fun hidePlayStoreFallback() {
        findViewById<View>(R.id.btnOpenPlayStore)?.visibility = View.GONE
    }

    /**
     * Open GameBox's Google Play listing. `market://` goes straight to the
     * in-store page; the https form covers a device with no Play Store client.
     * Neither is guaranteed on every build, so a failure returns quietly to the
     * retry hint rather than crashing a screen the player cannot leave.
     */
    private fun openPlayListing() {
        val http = Intent(
            Intent.ACTION_VIEW,
            android.net.Uri.parse("https://play.google.com/store/apps/details?id=$packageName")
        )
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    android.net.Uri.parse("market://details?id=$packageName")
                )
            )
        } catch (e: android.content.ActivityNotFoundException) {
            Log.w("MainActivity", "No store app for market://, trying https: ${e.message}")
            try {
                startActivity(http)
            } catch (e2: android.content.ActivityNotFoundException) {
                Log.w("MainActivity", "No app can open the listing: ${e2.message}")
                showGateStatus(R.string.update_required_retry_hint)
            }
        }
    }

    private fun setUpdateBusy(busy: Boolean) {
        val button = findViewById<View>(R.id.btnUpdateNow) ?: return
        button.isEnabled = !busy
        button.alpha = if (busy) 0.65f else 1f
        if (busy) showGateStatus(R.string.update_required_opening)
    }

    private fun showGateStatus(textRes: Int) {
        findViewById<TextView>(R.id.gateStatus)?.let {
            it.setText(textRes)
            it.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()

        /* GATE CLOSED: nothing normal may run. A silent re-check is what opens
           the app after a manual Play Store update, or after the player
           connects to the network and taps Retry. */
        if (!homeShown) {
            updateGate?.onResume()
            return
        }

        // Re-scan in the background; the grid updates when it lands. This used
        // to read every game file on the main thread on every resume, so
        // returning from a game could stall the UI.
        refreshGames()

        // Notification bookkeeping: opening the shell today silences today's
        // reminder, and a freshly installed game can announce itself once.
        SettingsManager.markOpenedToday()
        if (gamesLoaded) {
            checkForNewGames()
            maybeHandlePendingRoute()
        }

        maybeAskNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingRoute = intent.getStringExtra(EXTRA_NOTIF_ROUTE)
        maybeHandlePendingRoute()
    }

    /**
     * Hidden entry: seven taps on the footer within five seconds opens the
     * private sign-in screen.
     *
     * It uses an OnTouchListener, NOT setOnClickListener, on purpose. A click
     * listener marks the TextView clickable and TalkBack then announces
     * "double-tap to activate" - a hint to every player. This way the footer
     * looks, sounds and behaves exactly as it always has, and there is no
     * button, icon, label or menu item anywhere in the normal UI.
     *
     * The gesture is only the doorway. The password, the `admin` claim and the
     * server-side token check in the analytics Worker are the actual gate.
     */
    private fun wireHiddenEntry(footer: View) {
        footer.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (footerTaps == 0 || now - footerFirstTapAt > HIDDEN_ENTRY_WINDOW_MS) {
                    footerTaps = 1
                    footerFirstTapAt = now
                } else {
                    footerTaps++
                }
                if (footerTaps >= HIDDEN_ENTRY_TAPS) {
                    footerTaps = 0
                    startActivity(
                        com.redundantstudios.arcade.admin.AdminLoginActivity.intent(this)
                    )
                    overridePendingTransition(0, 0)
                }
            }
            true
        }
    }

    override fun onStop() {
        super.onStop()
        // A half-finished gesture must not survive leaving Home.
        footerTaps = 0
    }

    override fun onDestroy() {
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    /**
     * Reads the game catalogue on a background thread and rebinds Home when it
     * is done. Safe to call repeatedly: only one scan runs at a time.
     *
     * Everything that needs the catalogue - the mode grid, the new-game check,
     * and a notification route that targets a game - waits for this callback
     * instead of assuming the list is already populated.
     */
    private fun refreshGames() {
        if (scanInFlight) return
        scanInFlight = true
        val appContext = applicationContext
        try {
            scanExecutor.execute {
                val games = try {
                    ManifestParser.scanGames(appContext)
                } catch (t: Throwable) {
                    Log.e("MainActivity", "game scan failed", t)
                    emptyList()
                }
                runOnUiThread {
                    scanInFlight = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    allGames = games
                    gamesLoaded = true
                    bindHome()
                    if (!homeViewReported) {
                        homeViewReported = true
                        com.redundantstudios.arcade.analytics.AnalyticsRecorder
                            .homeShown(this, games.size)
                    }
                    checkForNewGames()
                    maybeHandlePendingRoute()
                }
            }
        } catch (e: Throwable) {
            // The executor can be shut down if the activity is going away.
            scanInFlight = false
            Log.w("MainActivity", "game scan not started: ${e.message}")
        }
    }

    /** Handles a notification route once the catalogue is available. */
    private fun maybeHandlePendingRoute() {
        val route = pendingRoute ?: return
        if (!gamesLoaded) return
        pendingRoute = null
        handleRoute(route)
    }

    /** Deep links from notifications: `game:<id>`, `all_games`, or `home`. */
    private fun handleRoute(route: String) {
        when {
            route.startsWith("game:") -> {
                val id = route.removePrefix("game:")
                val game = allGames.find { it.id == id } ?: return
                // Orientation decides the motion: a landscape game rises from the
                // bottom, a portrait game uses the ordinary page slide.
                ShellTransition.openGame(this, game.orientation.equals("landscape", ignoreCase = true))
                startActivity(
                    Intent(this, GameActivity::class.java).apply {
                        putExtra("game_id", game.id)
                        putExtra("players_preselect", ModeActivity.NO_PRESELECT)
                        putExtra("launch_source", "notification")
                    }
                )
            }
            route == "all_games" -> {
                ShellTransition.open(this)
                startActivity(
                    Intent(this, ModeActivity::class.java).apply {
                        putExtra(ModeActivity.EXTRA_ALL_GAMES, true)
                    }
                )
            }
        }
    }

    /**
     * News: when the set of installed games grows, announce the first new
     * title once. The first run only seeds the baseline (no spam on install).
     */
    private fun checkForNewGames() {
        val ids = allGames.map { it.id }.sorted()
        val stored = SettingsManager.knownGameIds
        if (stored.isEmpty()) {
            SettingsManager.knownGameIds = ids.joinToString(",")
            return
        }
        val known = stored.split(",").filter { it.isNotBlank() }.toSet()
        val fresh = ids.filter { it !in known }
        if (fresh.isEmpty()) return
        SettingsManager.knownGameIds = ids.joinToString(",")
        if (ArcadeNotifier.canPost(this)) {
            val game = allGames.find { it.id == fresh.first() } ?: return
            ArcadeNotifier.postNews(this, game, fresh.size - 1)
        }
    }

    /**
     * One-shot permission moment, asked on the FIRST launch.
     *
     * This used to wait until the player had finished their first game, on the
     * theory that a task-completion moment converts better. The director asked
     * for it at install instead, so the trigger moved - but the "once, ever"
     * rule is unchanged: declined or dismissed, it never auto-asks again, and
     * the Settings row remains the manual path.
     *
     * Asked a beat after the home screen settles rather than during onCreate,
     * because an explainer over an empty layout looks like a crash.
     */
    private fun maybeAskNotificationPermission() {
        if (SettingsManager.notifPromptShown) return
        if (ArcadeNotifier.canPost(this)) {
            SettingsManager.notifPromptShown = true
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            SettingsManager.notifPromptShown = true
            return
        }
        SettingsManager.notifPromptShown = true
        val root = findViewById<View>(android.R.id.content)
        root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            AlertDialog.Builder(this)
                .setTitle(R.string.notif_perm_title)
                .setMessage(R.string.notif_perm_body)
                .setPositiveButton(R.string.enable) { _, _ ->
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
                }
                .setNegativeButton(R.string.not_now, null)
                .show()
        }, 900)
    }
    companion object {
        const val EXTRA_NOTIF_ROUTE = "notif_route"

        /** QA-only debug hook; see [readDebugUpdateOverride]. */
        private const val EXTRA_UPDATE_OVERRIDE = "update_override"

        private const val GATE_CHECKING = 0
        private const val GATE_REQUIRED = 1
        private const val GATE_FAILED = 2

        /** Hidden entry: this many taps on the footer, inside this window. */
        private const val HIDDEN_ENTRY_TAPS = 7
        private const val HIDDEN_ENTRY_WINDOW_MS = 5_000L
    }

    /** Keeps the All Games band, the grid and the empty state in sync. */
    private fun bindHome() {
        val modes = deriveModes(allGames) + partyTile(partyGameCount(allGames))

        (findViewById<RecyclerView>(R.id.modeRecyclerView).adapter as? ModeAdapter)
            ?.updateModes(modes)

        findViewById<TextView>(R.id.allGamesSubtitle).text =
            getString(R.string.all_games_count, allGames.size)

        // Do not flash "no games" while the first background scan is running.
        findViewById<View>(R.id.emptyState).visibility =
            if (gamesLoaded && modes.isEmpty()) View.VISIBLE else View.GONE
    }

    /** How many games are actually in the Party category right now. */
    private fun partyGameCount(games: List<GameManifest>): Int =
        games.count { it.id in ModeActivity.PARTY_GAME_IDS }

    private fun deriveModes(games: List<GameManifest>): List<GameMode> {
        /* PARTY GAMES ARE EXCLUDED FROM THE N-PLAYER GRID.
           The grid is built from each game's own minPlayers..maxPlayers range,
           so one game declaring "3-10" used to conjure a 6 PLAYER, 7 PLAYER,
           8 PLAYER, 9 PLAYER and 10 PLAYER tile - tiles for player counts no
           other game supports and that the party games were never meant to be
           browsed by. Party games live under the PARTY GAMES tile instead, and
           they are not a player-count category at all.

           Last Balloon's manifest is now an honest 3-5, and this guard makes the
           rule structural: adding a party game can never repopulate the N-player
           grid again, whatever its manifest says. */
        val bucketed = games.filter { it.id !in ModeActivity.PARTY_GAME_IDS }
        /* The grid stops at five. A game declaring 6..10 players kept
         * conjuring 6, 7, 8, 9 and 10 PLAYER tiles - categories for counts
         * nothing in the catalogue offers, and the source of the stray "6
         * PLAYER" card. Party-sized games belong under PARTY GAMES. */
        val counts = bucketed.flatMap {
            val lo = it.minPlayers.coerceAtLeast(1)
            val hi = minOf(it.maxPlayers, MAX_N_PLAYER_TILE)
            if (lo > hi) emptyList() else (lo..hi).toList()
        }
        val supportedCounts = counts.distinct().sorted()
        // Design--ref palette: all saturated enough to carry white text
        val colors = listOf("#E53935", "#1E88E5", "#43A047", "#F9A825", "#8E24AA")

        return supportedCounts.mapIndexed { index, count ->
            val gameCount = ModeActivity.filterGames(bucketed, count).size
            GameMode(
                playerCount = count,
                label = "${count} PLAYER",
                color = colors[index % colors.size],
                gameCount = gameCount
            )
        }.filter { it.gameCount > 0 }
    }

    /**
     * The fixed "Party games" tile: always last on the grid, opening the
     * party-games category page (Truth or Dare, Last Balloon and future party
     * games).
     *
     * gameCount is the REAL number of games in the category, so the tile can
     * say "2 games" instead of a hardcoded "Coming soon" - which was flatly
     * wrong the moment the category had anything in it.
     */
    private fun partyTile(partyCount: Int) = GameMode(
        playerCount = GameMode.PARTY_TILE,
        label = "PARTY GAMES",
        color = "#E91E63",
        gameCount = partyCount
    )

    private fun startModeActivity(mode: GameMode) {
        val intent = Intent(this, ModeActivity::class.java).apply {
            putExtra(ModeActivity.EXTRA_PLAYER_COUNT, mode.playerCount)
        }
        ShellTransition.open(this)
        startActivity(intent)
    }
}
