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

        if (!AnalyticsBackend.isConfigured(context)) {
            Log.i(TAG, "worker skipped: analytics not configured")
            return Result.success()
        }
        if (AnalyticsStore.isOptedOut(context)) {
            EventQueue.clear(context)
            Log.i(TAG, "worker cleared queue: opted out")
            return Result.success()
        }

        Log.i(TAG, "worker start pending=${EventQueue.size(context)} attempt=$runAttemptCount")

        var batches = 0
        while (batches < MAX_BATCHES_PER_RUN) {
            val batch = EventQueue.peek(context, EventQueue.BATCH)
            if (batch.isEmpty()) {
                // An append can land between this peek and the worker ending.
                // The emit-side schedule() is dropped by KEEP while this work is
                // still RUNNING, so hand the remainder off explicitly.
                if (EventQueue.size(context) > 0) return handOff(context)
                Log.i(TAG, "worker finished: queue empty")
                return Result.success()
            }

            if (!sendResolved(context, batch)) {
                // Events stay in the queue. Give up after a handful of attempts
                // (the data is still on disk, and the next foreground retries
                // anyway) instead of failing the whole work chain for ever.
                return if (runAttemptCount >= MAX_ATTEMPTS) {
                    Log.w(TAG, "giving up after $runAttemptCount attempts; ${batch.size} events kept")
                    Result.failure()
                } else {
                    Log.i(TAG, "upload rejected; retrying with ${batch.size} events kept")
                    Result.retry()
                }
            }

            batches++
            if (batch.size < EventQueue.BATCH) {
                // Same window as above: events may have arrived while the last
                // batch was in flight.
                if (EventQueue.size(context) > 0) return handOff(context)
                Log.i(TAG, "worker finished: last batch acked")
                return Result.success()
            }
        }

        // More than MAX_BATCHES_PER_RUN were waiting: come back for the rest in
        // a chained run instead of waiting for the next app event or launch.
        return handOff(context)
    }

    /**
     * Uploads a batch and acknowledges whatever the server definitively settled.
     *
     * Returns false when the batch (or part of it) has to be retried.
     *
     * A 400 is different from every other failure: the server is saying the
     * PAYLOAD is invalid, so re-sending the identical bytes can never succeed.
     * Left alone such an event sits at the head of the queue for ever, and
     * because the queue is FIFO that stalls every event behind it - one bad
     * game id would silence analytics for good. So a rejected batch is split in
     * half and re-sent, narrowing the failure down to the single event that the
     * Worker refuses; that one event is dropped with a warning and the rest are
     * acked normally. Transient failures (network, 5xx, App Check, rate limit)
     * keep their normal retry behaviour and never drop anything.
     */
    private suspend fun sendResolved(context: Context, batch: List<String>): Boolean {
        val outcome = try {
            AnalyticsBackend.uploadBatch(context, batch)
        } catch (t: Throwable) {
            Log.w(TAG, "upload threw: ${t.message}")
            AnalyticsBackend.UploadOutcome.RETRY
        }

        return when (outcome) {
            AnalyticsBackend.UploadOutcome.ACCEPTED -> {
                EventQueue.ack(context, batch)
                Log.i(TAG, "upload accepted count=${batch.size} remaining=${EventQueue.size(context)}")
                true
            }

            AnalyticsBackend.UploadOutcome.RETRY -> false

            AnalyticsBackend.UploadOutcome.INVALID -> {
                if (batch.size == 1) {
                    // Isolated: this single event is what the server will not
                    // take. Dropping it is the only way forward short of
                    // stalling the queue for ever.
                    Log.w(TAG, "dropping event the server cannot accept: ${batch[0].take(200)}")
                    EventQueue.ack(context, batch)
                    true
                } else {
                    val half = batch.size / 2
                    val first = sendResolved(context, batch.subList(0, half))
                    val second = sendResolved(context, batch.subList(half, batch.size))
                    first && second
                }
            }
        }
    }

    /**
     * Asks for a follow-up run. [UploadScheduler.continueAfterWorker] is the
     * policy that actually works from inside a running worker: KEEP would be
     * ignored because this work is still unfinished, APPEND_OR_REPLACE is not.
     */
    private fun handOff(context: Context): Result {
        val pending = EventQueue.size(context)
        if (pending > 0) {
            Log.i(TAG, "worker handing off pending=$pending")
            UploadScheduler.continueAfterWorker(context)
        }
        return Result.success()
    }

    companion object {
        private const val TAG = "UploadWorker"
        private const val MAX_BATCHES_PER_RUN = 5
        private const val MAX_ATTEMPTS = 8
    }
}
