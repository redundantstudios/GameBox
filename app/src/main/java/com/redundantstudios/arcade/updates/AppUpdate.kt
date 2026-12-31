package com.redundantstudios.arcade.updates

import android.content.Context
import android.content.IntentSender
import android.os.Handler
import android.os.Looper
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.fragment.app.FragmentActivity
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
// Play Core 2.x moved these three out of ...core.appupdate into
// ...core.install.model. The 1.x paths still in most tutorials do not compile.
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The only place in the app that talks to Play Core.
 *
 * Play only ever reports an update for a package that was installed **from
 * Google Play**. A sideloaded build - which is every `./deploy.bat` install -
 * gets no answer, and that is the correct behaviour, not a bug. The mandatory
 * gate therefore asks [UpdateGate] to decide what "no answer" means; this
 * class just reports what Play said.
 *
 * The background notification check ([UpdateCheckWorker]) still uses [check]
 * and [availableVersionCode]. The mandatory gate uses [inspect] because it
 * needs a single, timeout-bounded answer.
 */
object AppUpdate {

    enum class State {
        /** Not installed from Play, Play Store absent, or the task failed. */
        Unavailable,

        /** Running the newest published version. */
        UpToDate,

        /** A newer version is published and can be installed. */
        Available,

        /** We started a flow and Play is still working on it. */
        InProgress,
    }

    /** One completed answer from Play, with everything the gate needs. */
    data class Inspection(
        val status: Status,
        /** versionCode Play is offering; 0 when nothing is available. */
        val offeredVersionCode: Int = 0,
        /**
         * Play's in-app update priority for the offered release, 0-5.
         *
         * It is set per release with `inAppUpdatePriority` and Play aggregates
         * it across every version code between the one installed and the
         * latest, so a single high-priority release keeps its weight for
         * anyone who has not yet passed it. [UpdateGate] blocks only at
         * [UpdateGate.MANDATORY_PRIORITY] and above; an ordinary release must
         * therefore be rolled out at 0-3 or it will lock everyone older.
         */
        val priority: Int = 0
    ) {
        enum class Status {
            /** Running the newest published version. */
            UpToDate,

            /** A newer release is published and should be installed. */
            UpdateAvailable,

            /** An earlier update flow is still running. */
            InProgress,

            /** Play could not be asked (offline, Play Store error, timeout). */
            Failed,
        }
    }

    /**
     * Ask Play once, with a hard timeout.
     *
     * A Play Core task can hang forever on a device with no Play Store or a
     * broken account, and a startup gate must never wait forever. The first
     * answer wins: the timeout and the task callback race through one
     * [AtomicBoolean], so the gate cannot be told "failed" after it has
     * already opened.
     */
    fun inspect(
        context: Context,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        onResult: (Inspection) -> Unit
    ) {
        val answered = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())

        val timeout = Runnable {
            if (answered.compareAndSet(false, true)) {
                onResult(Inspection(Inspection.Status.Failed))
            }
        }
        handler.postDelayed(timeout, timeoutMs)

        val finish: (Inspection) -> Unit = { inspection ->
            if (answered.compareAndSet(false, true)) {
                handler.removeCallbacks(timeout)
                onResult(inspection)
            }
        }

        try {
            AppUpdateManagerFactory.create(context).appUpdateInfo
                .addOnSuccessListener { info ->
                    val status = when (info.updateAvailability()) {
                        UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ->
                            Inspection.Status.InProgress

                        UpdateAvailability.UPDATE_AVAILABLE ->
                            Inspection.Status.UpdateAvailable

                        /* UPDATE_NOT_AVAILABLE - and anything newer the SDK
                           may add - means "nothing to install right now". */
                        else -> Inspection.Status.UpToDate
                    }

                    val offered =
                        if (status == Inspection.Status.UpdateAvailable) {
                            runCatching { info.availableVersionCode() }.getOrDefault(0)
                        } else {
                            0
                        }

                    /* The update policy lives in this number: Play decides how
                       strongly an update is pushed, and the gate only blocks
                       when Play says it is high priority. */
                    val priority =
                        runCatching { info.updatePriority() }.getOrDefault(0)

                    android.util.Log.d(
                        "AppUpdate",
                        "Play: availability=${info.updateAvailability()} offered=$offered priority=$priority"
                    )

                    finish(Inspection(status, offered, priority))
                }
                .addOnFailureListener { e ->
                    android.util.Log.d("AppUpdate", "Play query failed: ${e.message}")
                    finish(Inspection(Inspection.Status.Failed))
                }
        } catch (_: Throwable) {
            // Play Store missing, not signed in, or an OEM store in the way.
            finish(Inspection(Inspection.Status.Failed))
        }
    }

    /**
     * Ask Play what the current state is. Safe from a background [Context] -
     * only starting a flow needs an Activity. Used by the notification worker.
     */
    fun check(context: Context, onState: (State) -> Unit) {
        try {
            AppUpdateManagerFactory.create(context).appUpdateInfo
                .addOnSuccessListener { info ->
                    onState(
                        when {
                            info.updateAvailability() ==
                                UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ->
                                State.InProgress

                            info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE ->
                                State.Available

                            else -> State.UpToDate
                        }
                    )
                }
                .addOnFailureListener { onState(State.Unavailable) }
        } catch (_: Throwable) {
            onState(State.Unavailable)
        }
    }

    /** versionCode of the update on offer, or 0 when there is nothing to offer. */
    fun availableVersionCode(context: Context, onResult: (Int) -> Unit) {
        try {
            AppUpdateManagerFactory.create(context).appUpdateInfo
                .addOnSuccessListener { info ->
                    onResult(
                        if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
                            runCatching { info.availableVersionCode() }.getOrDefault(0)
                        } else 0
                    )
                }
                .addOnFailureListener { onResult(0) }
        } catch (_: Throwable) {
            onResult(0)
        }
    }

    /**
     * Launch the mandatory update flow.
     *
     * IMMEDIATE only. FLEXIBLE lets the player keep using the app while it
     * downloads, which is exactly what a mandatory gate must not allow. If
     * the listing or the device does not permit IMMEDIATE, this reports
     * [Outcome.Failed] and the gate stays closed rather than silently
     * downgrading the requirement.
     *
     * [UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS] is a resume:
     * Play already has the download, so the flow is restarted without a new
     * dialog.
     */
    fun startImmediate(
        activity: FragmentActivity,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
        onOutcome: (Outcome) -> Unit
    ) {
        try {
            val manager = AppUpdateManagerFactory.create(activity)
            manager.appUpdateInfo.addOnSuccessListener { info ->
                val availability = info.updateAvailability()
                val resuming =
                    availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS

                if (availability != UpdateAvailability.UPDATE_AVAILABLE && !resuming) {
                    onOutcome(Outcome.NothingToDo)
                    return@addOnSuccessListener
                }

                if (!runCatching {
                        info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)
                    }.getOrDefault(false)
                ) {
                    // Never fall back to FLEXIBLE: that would hand the app back
                    // to the player mid-update.
                    onOutcome(Outcome.Failed)
                    return@addOnSuccessListener
                }

                try {
                    manager.startUpdateFlowForResult(
                        info,
                        launcher,
                        AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build()
                    )
                    onOutcome(Outcome.Started)
                } catch (_: IntentSender.SendIntentException) {
                    onOutcome(Outcome.Failed)
                } catch (_: Throwable) {
                    onOutcome(Outcome.Failed)
                }
            }.addOnFailureListener {
                onOutcome(Outcome.Failed)
            }
        } catch (_: Throwable) {
            onOutcome(Outcome.Failed)
        }
    }

    enum class Outcome {
        /** The player accepted; Play now owns the rest. */
        Started,

        /** The flow failed, or Play refused to start it. */
        Failed,

        /** Already on the newest version by the time we asked. */
        NothingToDo,
    }

    /**
     * Launch the OPTIONAL update flow for an ordinary (priority 0-3) release.
     *
     * FLEXIBLE only: the player keeps playing while it downloads in the
     * background, and Play restarts the app itself to finish installing -
     * which is why the dialog copy says the app restarts. There is no
     * callback to babysit: Play handles consent, download, install and
     * restart end to end. A failure is logged and nothing else happens;
     * an optional update must never trap the player the way the mandatory
     * gate must not let them past.
     */
    fun startFlexible(
        activity: FragmentActivity,
        launcher: ActivityResultLauncher<IntentSenderRequest>
    ) {
        try {
            val manager = AppUpdateManagerFactory.create(activity)
            manager.appUpdateInfo.addOnSuccessListener { info ->
                if (info.updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE) {
                    android.util.Log.d("AppUpdate", "Flexible: nothing to do")
                    return@addOnSuccessListener
                }
                if (!runCatching {
                        info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
                    }.getOrDefault(false)
                ) {
                    android.util.Log.w("AppUpdate", "Flexible update not allowed on this device")
                    return@addOnSuccessListener
                }
                try {
                    manager.startUpdateFlowForResult(
                        info,
                        launcher,
                        AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build()
                    )
                } catch (e: Throwable) {
                    android.util.Log.w("AppUpdate", "Flexible flow failed: ${e.message}")
                }
            }.addOnFailureListener {
                android.util.Log.w("AppUpdate", "Flexible query failed: ${it.message}")
            }
        } catch (e: Throwable) {
            android.util.Log.w("AppUpdate", "Flexible start failed: ${e.message}")
        }
    }

    /** How long to wait for Play before treating the check as failed. */
    private const val DEFAULT_TIMEOUT_MS = 12_000L
}
