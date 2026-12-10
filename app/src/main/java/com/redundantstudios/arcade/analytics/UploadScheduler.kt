package com.redundantstudios.arcade.analytics

import android.content.Context
import android.util.Log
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
 * Uses a UNIQUE one-time request with KEEP: calling this from every event and
 * every screen change cannot stack work, and a batch already in flight is not
 * restarted. Backoff is exponential from 30 s, which is the retry strategy for
 * both "no network" and "Play Integrity verdict not ready yet".
 */
internal object UploadScheduler {

    private const val TAG = "AnalyticsUpload"
    private const val WORK_NAME = "analytics-upload"

    fun schedule(context: Context) {
        try {
            if (!AnalyticsBackend.isConfigured(context)) return
            if (EventQueue.size(context) == 0) return

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        } catch (t: Throwable) {
            Log.w(TAG, "schedule failed: ${t.message}")
        }
    }
}
