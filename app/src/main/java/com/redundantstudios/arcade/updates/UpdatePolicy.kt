package com.redundantstudios.arcade.updates

import android.util.Log
import com.redundantstudios.arcade.BuildConfig
import java.net.HttpURLConnection
import java.net.URL

/**
 * The server-side floor under the mandatory update gate.
 *
 * WHY THIS EXISTS: Play's `inAppUpdatePriority` travels through the Play
 * Store app's metadata cache, which can sit at the OLD value for up to a
 * day after a rollout. During that window Play Core honestly reports
 * "priority 0" for a priority-5 release, and a gate that trusts only that
 * number lets every outdated build through (release 19, 2026-12-31: three
 * test devices, all CLEAR, all with priority=0 while the Play API said 5).
 *
 * This check is the instant, developer-controlled second opinion: the
 * Cloudflare Worker serves one public number, `minVersionCode`, that says
 * "any build below this must be locked out". It is live the moment it is
 * deployed - no device-side cache in the way beyond a 60-second edge
 * cache.
 *
 * PRIVACY: this is a bare GET with no parameters, no identifiers and no
 * per-user state - the same request from every phone, indistinguishable
 * from a health check. It carries nothing the Worker can use to profile
 * anyone, which is why it is public like /v1/config rather than going
 * through the App Check ingest path.
 *
 * FAILURE BEHAVIOUR: offline, DNS failure, timeout, malformed body - all
 * report "no server floor". The gate then falls back to Play's answer
 * alone, exactly as it did before this class existed. A server that
 * cannot be asked must never brick the app.
 */
object UpdatePolicy {

    private const val TAG = "UpdatePolicy"
    private const val TIMEOUT_MS = 4_000

    /**
     * The minimum versionCode the backend currently enforces, or 0 when the
     * answer is unknown (offline/unparsed). 0 means "no floor" to the gate.
     */
    data class Policy(val minVersionCode: Int)

    fun fetch(baseUrl: String, onResult: (Policy) -> Unit) {
        Thread {
            var min = 0
            try {
                val conn = URL("${baseUrl.trimEnd('/')}/v1/app-config")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false
                try {
                    if (conn.responseCode == 200) {
                        conn.inputStream.bufferedReader().use { reader ->
                            // A tiny fixed payload; read at most a page so a
                            // misbehaving endpoint cannot stall the gate.
                            val chars = CharArray(1024)
                            val n = reader.read(chars)
                            val body = if (n > 0) String(chars, 0, n) else ""
                            val regex = Regex("\"minVersionCode\"\\s*:\\s*(\\d+)")
                            min = regex.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        }
                    } else {
                        Log.w(TAG, "app-config HTTP ${conn.responseCode}")
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "app-config unreachable: ${e.message}")
            }
            val result = Policy(min)
            Log.d(TAG, "server floor: minVersionCode=${result.minVersionCode} installed=${BuildConfig.VERSION_CODE}")
            onResult(result)
        }.start()
    }
}
