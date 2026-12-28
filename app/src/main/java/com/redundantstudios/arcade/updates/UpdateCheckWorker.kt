package com.redundantstudios.arcade.updates

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.redundantstudios.arcade.notifications.ArcadeNotifier
import com.redundantstudios.arcade.util.SettingsManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Background update check, every six hours.
 *
 * Only ever runs on a package installed from Play - anything else gets
 * [AppUpdate.State.Unavailable] and this worker does nothing. Cheap enough to
 * run often; the notification is deduped per offered versionCode.
 */
class UpdateCheckWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext

        if (!ArcadeNotifier.canPost(context)) return Result.success()

        // Nothing to say to someone who never asked to hear from us.
        if (!SettingsManager.newsEnabled) return Result.success()

        /* Play's callbacks are posted to the main thread. This worker runs on
           WorkManager's background thread, so it is the only thread allowed
           to wait here. Never block inside the callbacks: an earlier version
           awaited a latch inside AppUpdate.check's callback, which runs on the
           main thread, and Play vitals recorded ANRs in
           UpdateCheckWorker.doWork (main thread Timed Waiting in await).

           The notice needs two async answers: is an update available, and if
           so what versionCode is on offer. `finished` is counted down only
           after both steps are done (or anything other than Available comes
           back); the worker thread waits with a timeout so a silent Play
           Store cannot pin the job. */
        val finished = CountDownLatch(1)
        AppUpdate.check(context) { state ->
            if (state == AppUpdate.State.Available) {
                AppUpdate.availableVersionCode(context) { offered ->
                    try {
                        // Already offered in-app for this release, or already announced.
                        if (offered > 0 &&
                            SettingsManager.updatePromptedVersion != offered &&
                            SettingsManager.updateNotifiedVersion != offered
                        ) {
                            SettingsManager.updateNotifiedVersion = offered
                            ArcadeNotifier.postUpdateAvailable(context, force = true)
                        }
                    } finally {
                        finished.countDown()
                    }
                }
            } else {
                finished.countDown()
            }
        }
        finished.await(30, TimeUnit.SECONDS)

        return Result.success()
    }
}

/**
 * Fires when Play installs an update, so "the update finished" reaches the
 * player even if they do not reopen the app straight away.
 *
 * The cold-start comparison in [UpdateCoordinator] is the backstop for the
 * case where this is missed (the receiver does not fire when the update
 * arrives as part of a Play-driven restart on some OEM builds).
 */
class PackageReplacedReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
        val context = ctx ?: return
        if (intent?.action != android.content.Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!ArcadeNotifier.canPost(context)) return
        // Never announce an update to an install that has only just arrived.
        if (SettingsManager.lastSeenVersion == null) return
        ArcadeNotifier.postUpdateComplete(context)
    }
}