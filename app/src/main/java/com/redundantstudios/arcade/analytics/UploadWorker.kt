package com.redundantstudios.arcade.analytics

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * Drains the outbox in confirmed batches.
 *
 * An event leaves the queue ONLY after the backend has accepted it, so a retry
 * can never lose telemetry - and can never duplicate it either: every event
 * carries a UUID that the ingest function uses as its document id, so a
 * re-sent batch is idempotent end to end.
 */
class UploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext

        if (!AnalyticsBackend.isConfigured(context)) return Result.success()
        if (AnalyticsStore.isOptedOut(context)) {
            EventQueue.clear(context)
            return Result.success()
        }

        var batches = 0
        while (batches < MAX_BATCHES_PER_RUN) {
            val batch = EventQueue.peek(context, EventQueue.BATCH)
            if (batch.isEmpty()) return Result.success()

            val accepted = try {
                AnalyticsBackend.uploadEvents(context, batch)
            } catch (t: Throwable) {
                Log.w(TAG, "upload threw: ${t.message}")
                false
            }

            if (!accepted) {
                // Events stay in the queue. Give up after a handful of attempts
                // (the data is still on disk, and the next foreground retries
                // anyway) instead of failing the whole work chain for ever.
                return if (runAttemptCount >= MAX_ATTEMPTS) {
                    Log.w(TAG, "giving up after $runAttemptCount attempts; ${batch.size} events kept")
                    Result.failure()
                } else {
                    Result.retry()
                }
            }

            EventQueue.ack(context, batch.size)
            batches++
            if (batch.size < EventQueue.BATCH) return Result.success()
        }

        // More than MAX_BATCHES_PER_RUN were waiting: come back for the rest.
        if (EventQueue.size(context) > 0) UploadScheduler.schedule(context)
        return Result.success()
    }

    companion object {
        private const val TAG = "UploadWorker"
        private const val MAX_BATCHES_PER_RUN = 5
        private const val MAX_ATTEMPTS = 8
    }
}
