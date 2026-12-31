package com.redundantstudios.arcade.updates

import android.app.Activity
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import com.redundantstudios.arcade.BuildConfig
import com.redundantstudios.arcade.util.SettingsManager

/**
 * Decides, once per launch, whether this build may be used at all.
 *
 * The rules:
 *
 *  - Play confirms a newer version AND (marks it high priority (>= 4) OR the
 *    backend floor [UpdatePolicy] is above the running versionCode) -> the
 *    gate closes. The "Update Required" screen is the only UI; there is no
 *    dismiss or skip. The backend floor covers the window where Play's own
 *    priority is still metadata-cached at 0 on the device.
 *  - Play confirms a newer version that is NOT high priority -> the gate
 *    opens, and the player is told about the update ONCE per offered release
 *    with a skippable dialog ([Result.Optional]). They may update or keep
 *    playing; an ordinary release must never lock anybody out.
 *  - Play says this is the newest   -> the gate opens and Home behaves exactly
 *    as before.
 *  - Play cannot be asked           -> show "Unable to Check for Updates" with
 *    Retry. We do NOT claim an update is mandatory, because it is unconfirmed.
 *  - This install did not come from Play -> the gate opens. In-app updates are
 *    impossible for a sideloaded build, so blocking would brick every tester,
 *    emulator and alternative-store install for ever.
 *
 * A confirmation is remembered against the running versionCode
 * ([SettingsManager.updateRequiredForVersion]) so an offline relaunch stays
 * blocked instead of quietly letting an outdated build through. The stored
 * code is compared with [BuildConfig.VERSION_CODE], so once the app updates
 * the old confirmation can never block the new build.
 */
class UpdateGate(private val activity: FragmentActivity) {

    sealed interface Result {
        /** Safe to show Home. */
        data object Clear : Result

        /** Not a Play install, so no in-app update is possible. Treated as clear. */
        data object NotFromPlay : Result

        /**
         * A newer ordinary release (priority < [MANDATORY_PRIORITY]) is on
         * offer. Home opens as normal; the caller shows the skippable
         * "update ready" dialog once per offered versionCode.
         */
        data class Optional(val offeredVersionCode: Int) : Result

        /** Play confirmed a newer version is available. Keep the gate closed. */
        data class Required(
            val offeredVersionCode: Int,
            /** Play was already mid-flow; resume it instead of asking again. */
            val resuming: Boolean
        ) : Result

        /** Play could not be asked and nothing was previously confirmed. */
        data object Unreachable : Result
    }

    /** True while normal app access is denied. */
    var locked = false
        private set

    private var listener: ((Result) -> Unit)? = null
    private var checkInFlight = false
    private var debugOverride: String? = null
    private var flowFinished: (() -> Unit)? = null

    /** True when the screen on display is the confirmed "Update Required" one. */
    private var requiredConfirmed = false

    private val launcher: ActivityResultLauncher<IntentSenderRequest> =
        activity.registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            val finished = flowFinished
            flowFinished = null
            finished?.invoke()

            if (result.resultCode == Activity.RESULT_OK) {
                /* Play normally installs and restarts the app on its own. If it
                   comes back without doing so, re-check shortly: that either
                   opens the gate (Play finished) or leaves it closed. */
                activity.window?.decorView?.postDelayed({
                    if (locked && !activity.isFinishing && !activity.isDestroyed) {
                        check(silent = true)
                    }
                }, RESULT_SETTLE_MS)
            }
        }

    /**
     * First check of the launch. [debugOverride] is ignored unless this is a
     * debug build - release builds cannot be forced into any state.
     */
    fun start(debugOverride: String?, onResult: (Result) -> Unit) {
        listener = onResult
        this.debugOverride = if (BuildConfig.DEBUG) debugOverride else null
        check()
    }

    /** User tapped Retry on the "unable to check" screen. */
    fun retry() {
        check()
    }

    /**
     * User tapped "Update Now", or Play had an interrupted flow worth resuming.
     * [onFlowEnded] runs when Play returns, so the button can be re-enabled and
     * a second tap is possible. [onLaunchFailed] runs when Play refuses to open
     * the flow at all - a device or account state we cannot fix - so the caller
     * can offer the Play Store listing instead of leaving a dead button.
     */
    fun updateNow(
        onFlowEnded: () -> Unit = {},
        onLaunchFailed: () -> Unit = {}
    ) {
        flowFinished = onFlowEnded
        AppUpdate.startImmediate(activity, launcher) { outcome ->
            when (outcome) {
                AppUpdate.Outcome.Started -> {
                    // The launcher receives the real result.
                }

                AppUpdate.Outcome.NothingToDo -> {
                    // Play no longer sees an update. Ask again to settle the
                    // gate rather than leaving a stale blocker on screen.
                    val finished = flowFinished
                    flowFinished = null
                    finished?.invoke()
                    check(silent = true)
                }

                AppUpdate.Outcome.Failed -> {
                    val finished = flowFinished
                    flowFinished = null
                    finished?.invoke()
                    onLaunchFailed()
                }
            }
        }
    }

    /**
     * Called from onResume while the gate is closed. Play may have installed
     * the update while we were backgrounded (manual Play Store install), so a
     * silent re-check is what opens the app without a restart.
     */
    fun onResume() {
        if (!locked || checkInFlight) return
        check(silent = true)
    }

    private fun check(silent: Boolean = false) {
        if (checkInFlight) return
        checkInFlight = true

        val forced = debugOverride
        if (forced != null) {
            checkInFlight = false
            applyDebugOverride(forced)
            return
        }

        if (!isInstalledFromPlay()) {
            checkInFlight = false
            SettingsManager.updateRequiredForVersion = 0
            android.util.Log.d(TAG, "decision: CLEAR (installer is not $PLAY_STORE_PACKAGE - sideload/debug build, in-app update impossible)")
            finish(Result.NotFromPlay)
            return
        }

        /* Both answers are asked IN PARALLEL, not one after the other: the
           floor fetch used to start inside Play's callback, which stacked
           the two timeouts (12s + 4s) onto a slow launch. Started together,
           the slowest single answer is the wait, and a backend that is
           down costs nothing that was not already being paid to Play. */
        var playAnswer: AppUpdate.Inspection? = null
        var floorAnswer: UpdatePolicy.Policy? = null

        fun combineIfReady() {
            val inspection = playAnswer ?: return
            val policy = floorAnswer ?: return
            checkInFlight = false
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                decide(inspection, policy, silent)
            }
        }

        AppUpdate.inspect(activity) { inspection ->
            synchronized(this) {
                playAnswer = inspection
                combineIfReady()
            }
        }

        UpdatePolicy.fetch(BuildConfig.ANALYTICS_BASE_URL) { policy ->
            synchronized(this) {
                floorAnswer = policy
                combineIfReady()
            }
        }
    }

    /**
     * Combines Play's answer with the backend floor into one decision.
     *
     * The floor treats "update available" and "in progress" the same: either
     * way a newer build exists that the player must move to. Everything else
     * - up to date, check failed, sideloaded - is Play's word alone, because
     * the floor can only ever say "at least X", not "there is an update".
     *
     * An unreachable backend must never brick the app: a fetch that fails
     * reports minVersionCode 0, which leaves Play's verdict untouched.
     */
    private fun decide(
        inspection: AppUpdate.Inspection,
        policy: UpdatePolicy.Policy,
        silent: Boolean
    ) {
        val serverFloorBlocks =
            policy.minVersionCode > BuildConfig.VERSION_CODE &&
                (inspection.status == AppUpdate.Inspection.Status.UpdateAvailable ||
                    inspection.status == AppUpdate.Inspection.Status.InProgress)

        /* The gate used to decide in silence, so "the panel never came" had
           no evidence either way: a priority-0 release, a track the player
           is not on, and a failed Play query all looked identical from the
           phone. Every branch below now says what it saw first. */
        android.util.Log.d(
            TAG,
            "check: status=${inspection.status} offered=${inspection.offeredVersionCode} " +
                "priority=${inspection.priority} serverFloor=${policy.minVersionCode} " +
                "installed=${BuildConfig.VERSION_CODE}"
        )

        when (inspection.status) {
            AppUpdate.Inspection.Status.UpdateAvailable ->
                if (inspection.priority >= MANDATORY_PRIORITY || serverFloorBlocks) {
                    android.util.Log.d(TAG, "decision: BLOCK (priority ${inspection.priority}, serverFloor=${policy.minVersionCode})")
                    if (silent && requiredConfirmed) Unit
                    else block(inspection.offeredVersionCode, resuming = false)
                } else {
                    /* An ordinary release. Play offers it, but it is not
                       designated mandatory, so Home opens exactly as it
                       always did. The player is told about the update
                       ONCE per offered versionCode (updatePromptedVersion),
                       with a dialog they may accept or dismiss. A silent
                       re-check must not re-ask, and a locked screen (a
                       stale mandatory confirmation) stays put. */
                    SettingsManager.updateRequiredForVersion = 0
                    android.util.Log.d(TAG, "decision: CLEAR (priority ${inspection.priority} < $MANDATORY_PRIORITY - ordinary release)")
                    if (silent) {
                        if (locked) finish(Result.Clear)
                    } else {
                        /* Once per offered release: a versionCode already
                           asked about opens Home without another dialog,
                           exactly as if nothing was on offer. */
                        if (inspection.offeredVersionCode > 0 &&
                            SettingsManager.updatePromptedVersion ==
                            inspection.offeredVersionCode
                        ) {
                            finish(Result.Clear)
                        } else {
                            finish(Result.Optional(inspection.offeredVersionCode))
                        }
                    }
                }

            AppUpdate.Inspection.Status.InProgress ->
                if (silent && requiredConfirmed) Unit
                else block(inspection.offeredVersionCode, resuming = true)

            AppUpdate.Inspection.Status.UpToDate -> {
                /* The floor cannot upgrade "up to date" into a block on its
                   own - but a floor above the running version while Play
                   says nothing is available should not happen (the floor is
                   only ever set to an already-released versionCode). Trust
                   Play here; the next launch re-asks both. */
                SettingsManager.updateRequiredForVersion = 0
                if (!silent || locked) finish(Result.Clear)
            }

            AppUpdate.Inspection.Status.Failed -> {
                if (SettingsManager.updateRequiredForVersion ==
                    BuildConfig.VERSION_CODE
                ) {
                    // We already confirmed it; an offline check does not
                    // make the requirement disappear.
                    if (!(silent && requiredConfirmed)) {
                        block(offeredVersionCode = 0, resuming = false)
                    }
                } else {
                    if (!silent) finish(Result.Unreachable)
                }
            }
        }
    }

    private fun block(offeredVersionCode: Int, resuming: Boolean) {
        locked = true
        requiredConfirmed = true
        SettingsManager.updateRequiredForVersion = BuildConfig.VERSION_CODE
        // The caller decides whether to resume immediately; see MainActivity.
        listener?.invoke(Result.Required(offeredVersionCode, resuming))
    }

    private fun finish(result: Result) {
        val opensGate = result is Result.Clear || result is Result.NotFromPlay
        locked = !opensGate
        requiredConfirmed = false
        listener?.invoke(result)
    }

    /**
     * Only REAL Play installs can be updated in-app. Anything else - debug
     * builds, emulators without Play, OEM stores, manual APKs - must not be
     * locked out, because the update button would have nothing to talk to.
     */
    private fun isInstalledFromPlay(): Boolean {
        return try {
            val pm = activity.packageManager
            val installer =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(activity.packageName).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(activity.packageName)
                }
            installer == PLAY_STORE_PACKAGE
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * QA only, debug builds only. `adb shell am start ... --es update_override
     * mandatory` (also `optional`, `available`, `inprogress`, `error`,
     * `notplay`, `floor`). `available` is kept as an alias for `mandatory` so
     * existing QA scripts keep working; `optional` proves an ordinary release
     * never blocks; `floor` runs the REAL server-floor path end to end - a
     * live [UpdatePolicy] fetch against the deployed Worker, combined with a
     * simulated priority-0 Play answer - which is otherwise unreachable on a
     * sideloaded test phone (the floor only runs for Play installs, and an
     * adb install cannot fake the Play installer on every device).
     */
    private fun applyDebugOverride(value: String) {
        android.util.Log.d(TAG, "debug override: $value")
        when (value.lowercase()) {
            "mandatory", "available" ->
                block(BuildConfig.VERSION_CODE + 1, resuming = false)

            "optional" -> {
                // Simulates a priority 0-3 release: nothing may block, but the
                // skippable "update ready" dialog is offered (once per code).
                SettingsManager.updateRequiredForVersion = 0
                finish(Result.Optional(BuildConfig.VERSION_CODE + 1))
            }

            "floor" -> {
                // The full decide() path with the real backend answer: fetch
                // the deployed /v1/app-config, then combine it with a synthetic
                // "update available, priority 0" Play response. If the Worker
                // floor is above the running versionCode this must BLOCK with
                // the server floor as the only reason - exactly the state the
                // v19 rollout was in while every device still read priority 0.
                UpdatePolicy.fetch(BuildConfig.ANALYTICS_BASE_URL) { policy ->
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        decide(
                            AppUpdate.Inspection(
                                AppUpdate.Inspection.Status.UpdateAvailable,
                                BuildConfig.VERSION_CODE + 1,
                                priority = 0
                            ),
                            policy,
                            silent = false
                        )
                    }
                }
            }

            "inprogress" -> block(0, resuming = true)
            "error" -> finish(Result.Unreachable)
            "notplay" -> finish(Result.NotFromPlay)
            else -> finish(Result.Clear)
        }
    }

    companion object {
        private const val TAG = "UpdateGate"
        private const val PLAY_STORE_PACKAGE = "com.android.vending"
        private const val RESULT_SETTLE_MS = 1_500L

        /**
         * The only threshold that closes the gate. Google Play's update
         * priority runs 0-5; 4 ("high") and 5 are the releases we intend to
         * force, and everything below is an ordinary update that must never
         * interrupt play.
         */
        const val MANDATORY_PRIORITY = 4
    }
}
