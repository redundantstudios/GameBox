package com.redundantstudios.arcade.analytics

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Schedules the single outbox upload.
 *
 * Uses a UNIQUE one-time request: calling this from every event and every
 * screen change cannot stack work, and a batch already in flight is not
 * restarted. Backoff is exponential from 30 s, which is the retry strategy for
 * both "no network" and "Play Integrity verdict not ready yet".
 *
 * TWO POLICIES, ON PURPOSE
 * - [schedule] is the normal entry point (event, background, startup) and uses
 *   KEEP: a request that arrives while work is already pending or running is
 *   redundant, because that work drains the whole outbox.
 * - [continueAfterWorker] is for `UploadWorker` calling back into the scheduler
 *   as it finishes. KEEP would be a no-op there - the worker itself is still
 *   RUNNING, so its unique work counts as unfinished and the request would be
 *   dropped - which is exactly how a batch limit of five or an event appended
 *   during the final peek used to leave events waiting for the next launch.
 *   APPEND_OR_REPLACE chains a follow-up run to this one, and still enqueues it
 *   if this run is cancelled or fails.
 */
internal object UploadScheduler {

    private const val TAG = "AnalyticsUpload"
    private const val WORK_NAME = "analytics-upload"

    /** Normal entry point: event emitted, app backgrounded, process started. */
    fun schedule(context: Context) {
        enqueue(context, ExistingWorkPolicy.KEEP, "schedule")
    }

    /**
     * Called ONLY from inside [UploadWorker], after it has acked a batch or hit
     * its per-run batch limit. Never from ordinary app code.
     */
    fun continueAfterWorker(context: Context) {
        enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE, "worker continuation")
    }

    private fun enqueue(
        context: Context,
        policy: ExistingWorkPolicy,
        reason: String
    ) {
        try {
            if (!AnalyticsBackend.isConfigured(context)) {
                Log.i(TAG, "$reason skipped: analytics not configured")
                return
            }
            val pending = EventQueue.size(context)
            if (pending == 0) {
                Log.i(TAG, "$reason skipped: queue empty")
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, policy, request)
                .result
                .addListener(
                    {
                        Log.i(TAG, "$reason request for $pending pending event(s) submitted")
                    },
                    ContextCompat.getMainExecutor(context)
                )
        } catch (t: Throwable) {
            Log.w(TAG, "$reason failed: ${t.message}")
        }
    }
}
