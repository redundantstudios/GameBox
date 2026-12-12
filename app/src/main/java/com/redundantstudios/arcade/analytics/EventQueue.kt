package com.redundantstudios.arcade.analytics

import android.content.Context
import android.util.Log
import java.io.File

/**
 * The offline outbox.
 *
 * Events are appended to a single newline-delimited JSON file as they happen,
 * and removed only after the backend has confirmed the batch. A crash, a
 * reboot or a week offline therefore loses nothing: the file is the queue.
 *
 * WHY A FILE AND NOT WORKMANAGER DATA
 * WorkManager input data is capped at 10 KB and is not meant to hold a backlog;
 * a busy session alone can exceed that. The file also survives an
 * `am force-stop`, which a running Worker does not.
 *
 * WHY A CAP
 * A device that is permanently offline must not accumulate analytics for ever.
 * At 5,000 events (~1 MB) the oldest are dropped. Losing telemetry is always
 * preferable to filling the user's storage.
 */
internal object EventQueue {

    private const val TAG = "EventQueue"
    private const val DIR = "analytics"
    private const val FILE = "events.ndjson"

    /** Hard ceiling; oldest events are dropped first. */
    const val MAX_LINES = 5_000

    /** One upload invocation carries at most this many events (server limit 50). */
    const val BATCH = 50

    private val lock = Any()

    /**
     * Last known line count. The queue is only ever touched inside [lock], so
     * this cannot drift within the process. It exists because the recorder asks
     * for the size after EVERY event: re-reading a 5,000-line file on the main
     * thread for that would be a visible stall and pointless disk churn.
     */
    private var cachedLines = -1

    private fun file(context: Context): File {
        val dir = File(context.applicationContext.filesDir, DIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FILE)
    }

    /**
     * Appends one event and returns the new queue length, so the caller can
     * decide whether to flush without a second read.
     */
    fun append(context: Context, line: String): Int {
        try {
            synchronized(lock) {
                val f = file(context)
                f.appendText(line + "\n")
                cachedLines = if (cachedLines < 0) readLines(f).size else cachedLines + 1
                if (cachedLines > MAX_LINES) trimIfNeeded(f)
                return cachedLines
            }
        } catch (t: Throwable) {
            // Telemetry is never worth breaking a game over.
            Log.w(TAG, "append failed: ${t.message}")
            return -1
        }
    }

    fun size(context: Context): Int = try {
        synchronized(lock) {
            val f = file(context)
            if (cachedLines < 0) cachedLines = readLines(f).size
            cachedLines
        }
    } catch (t: Throwable) {
        0
    }

    /** First [max] events, oldest first. */
    fun peek(context: Context, max: Int = BATCH): List<String> = try {
        synchronized(lock) {
            val lines = readLines(file(context))
            cachedLines = lines.size
            if (lines.size > max) lines.subList(0, max).toList() else lines
        }
    } catch (t: Throwable) {
        Log.w(TAG, "peek failed: ${t.message}")
        emptyList()
    }

    /**
     * Drops the events that the backend just confirmed, identified by CONTENT.
     *
     * WHY NOT BY COUNT
     * The worker peeks a batch, uploads it over the network and only then acks.
     * In between, [append] can trim the file back to [TRIM_TO] once it crosses
     * [MAX_LINES] - and a trim removes the OLDEST lines, which are exactly the
     * ones being uploaded. Dropping a fixed count afterwards would then delete
     * newer, never-uploaded events. Matching the confirmed lines from the head
     * can only ever remove events the backend has already stored (the server is
     * idempotent on event_id, so a re-sent line is harmless, a deleted one is
     * not).
     */
    fun ack(context: Context, confirmed: List<String>) {
        if (confirmed.isEmpty()) return
        try {
            synchronized(lock) {
                val f = file(context)
                val lines = readLines(f)
                if (lines.isEmpty()) {
                    cachedLines = 0
                    return
                }

                // Normally the head of the file IS the first confirmed line. If a
                // trim already removed part of the batch, the head is a later
                // member of the same batch.
                val offset = confirmed.indexOf(lines[0])
                var drop = 0
                if (offset >= 0) {
                    while (offset + drop < confirmed.size &&
                        drop < lines.size &&
                        lines[drop] == confirmed[offset + drop]
                    ) {
                        drop++
                    }
                }
                if (drop == 0) {
                    // The head is not part of this batch (already trimmed, or a
                    // newer event): remove nothing rather than the wrong lines.
                    cachedLines = lines.size
                    return
                }

                val kept = lines.drop(drop)
                if (kept.isEmpty()) {
                    f.writeText("")
                } else {
                    f.writeText(kept.joinToString("\n", postfix = "\n"))
                }
                cachedLines = kept.size
                if (drop < confirmed.size) {
                    Log.i(TAG, "ack dropped $drop of ${confirmed.size} confirmed event(s)")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ack failed: ${t.message}")
            cachedLines = -1
        }
    }

    fun clear(context: Context) {
        try {
            synchronized(lock) {
                file(context).writeText("")
                cachedLines = 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "clear failed: ${t.message}")
            cachedLines = -1
        }
    }

    private fun readLines(f: File): List<String> {
        if (!f.exists()) return emptyList()
        return f.readLines().filter { it.isNotBlank() }
    }

    /** Drops the oldest events back to [TRIM_TO] once the cap is crossed. */
    private fun trimIfNeeded(f: File) {
        val lines = readLines(f)
        if (lines.size <= MAX_LINES) return
        val keep = lines.takeLast(TRIM_TO)
        f.writeText(keep.joinToString("\n", postfix = "\n"))
        cachedLines = keep.size
    }

    /** Leaves room so the file is rewritten only once every few hundred events. */
    private const val TRIM_TO = MAX_LINES - 500
}
