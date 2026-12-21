package com.redundantstudios.arcade.analytics

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.auth.FirebaseAuth
import com.redundantstudios.arcade.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * The cloud side of the pipeline.
 *
 * WHAT FIREBASE IS FOR HERE
 * Auth and App Check only, both free on the Spark plan. There are no Cloud
 * Functions and no Firestore: telemetry, validation, aggregation and dashboard
 * reads are served by the Cloudflare Worker in backend/cloudflare, which runs on
 * Cloudflare's free plan. That is the only way to keep this project at $0 with
 * no payment method, because Cloud Functions requires Blaze billing.
 *
 * CONFIGURED vs NOT CONFIGURED
 * A build is "configured" only when all three are true:
 *   - google-services.json was compiled in (google_app_id resource exists),
 *   - Firebase initialised,
 *   - [BuildConfig.ANALYTICS_BASE_URL] names the deployed Worker.
 * Otherwise events stay in the local outbox, no upload is scheduled, and the
 * hidden admin screen says the backend is not set up. Nothing pretends to have
 * reached the cloud when it has not.
 */
object AnalyticsBackend {

    private const val TAG = "AnalyticsBackend"

    private const val CALL_TIMEOUT_MS = 25_000
    private const val APP_CHECK_TIMEOUT_SECONDS = 20L

    /** The Worker origin, supplied at build time; blank means "not set up". */
    val baseUrl: String
        get() = BuildConfig.ANALYTICS_BASE_URL.trimEnd('/')

    fun isConfigured(context: Context): Boolean = try {
        val resId = context.resources.getIdentifier(
            "google_app_id", "string", context.packageName
        )
        resId != 0 &&
            FirebaseApp.getApps(context).isNotEmpty() &&
            baseUrl.isNotBlank()
    } catch (t: Throwable) {
        false
    }

    /**
     * Play Integrity in release, debug provider in debug builds.
     *
     * The debug provider prints a token in logcat which must be registered in
     * the Firebase console (App Check -> Apps -> Manage debug tokens). That
     * token is per-developer and is never committed to the repository.
     */
    fun initAppCheck(context: Context) {
        if (!isConfigured(context)) return
        try {
            val appCheck = FirebaseAppCheck.getInstance()
            if (BuildConfig.DEBUG) {
                appCheck.installAppCheckProviderFactory(
                    com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory.getInstance()
                )
            } else {
                appCheck.installAppCheckProviderFactory(
                    com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory.getInstance()
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "App Check not installed: ${t.message}")
        }
    }

    // ------------------------------------------------------------------ upload

    /**
     * What an upload attempt means for the queue.
     *
     * ACCEPTED - the Worker stored the batch; safe to acknowledge.
     * INVALID  - a permanent validation rejection (HTTP 400). The bytes are the
     *            problem, so the same request can never be accepted; the caller
     *            must isolate the offending event instead of retrying for ever.
     * RETRY    - anything that can succeed later (network, 5xx, 401/403, 429).
     *            The events stay queued.
     */
    enum class UploadOutcome { ACCEPTED, INVALID, RETRY }

    /**
     * Sends one batch.
     *
     * The App Check token is single-use on Google's side. A retry can therefore
     * arrive with an already-consumed token; the Worker accepts that case
     * because event ids make the write idempotent. If the token is genuinely
     * rejected, one forced refresh is attempted before giving up.
     */
    fun uploadBatch(context: Context, batch: List<String>): UploadOutcome {
        if (!isConfigured(context) || batch.isEmpty()) return UploadOutcome.RETRY
        return try {
            val events = JSONArray()
            batch.forEach { events.put(JSONObject(it)) }
            val body = JSONObject()
                .put("schema", EventCatalog.SCHEMA_VERSION)
                .put("events", events)
                .toString()

            var response = postIngest(context, body, forceAppCheckRefresh = false)
            if (response.code == 401) {
                Log.w(TAG, "App Check token rejected; refreshing once")
                response = postIngest(context, body, forceAppCheckRefresh = true)
            }

            if (response.code !in 200..299) {
                Log.w(TAG, "upload rejected (${response.code}): ${response.body.take(200)}")
                return if (response.code == 400) UploadOutcome.INVALID else UploadOutcome.RETRY
            }
            val json = JSONObject(response.body)
            val rejected = json.optInt("rejected", 0)
            if (rejected > 0) Log.w(TAG, "server rejected $rejected event(s) in this batch")
            UploadOutcome.ACCEPTED
        } catch (t: Throwable) {
            Log.w(TAG, "upload failed: ${t.message}")
            UploadOutcome.RETRY
        }
    }

    private fun postIngest(
        context: Context,
        body: String,
        forceAppCheckRefresh: Boolean
    ): HttpResponse {
        val token = appCheckToken(forceAppCheckRefresh)
            ?: return HttpResponse(401, "no App Check token")
        return http(
            method = "POST",
            url = "$baseUrl/v1/ingest",
            body = body,
            headers = mapOf(
                "Content-Type" to "application/json",
                "X-Firebase-AppCheck" to token
            )
        )
    }

    private fun appCheckToken(forceRefresh: Boolean): String? = try {
        Tasks.await(
            FirebaseAppCheck.getInstance().getAppCheckToken(forceRefresh),
            APP_CHECK_TIMEOUT_SECONDS,
            TimeUnit.SECONDS
        ).token
    } catch (t: Throwable) {
        Log.w(TAG, "App Check token unavailable: ${t.message}")
        null
    }

    // ------------------------------------------------------------------- admin

    /** The Worker rejected the admin token (expired, revoked or not admin). */
    class NotAuthorizedException : Exception("Authentication failed.")

    /** The Worker could not be reached at all. */
    class NetworkException(cause: Throwable) : Exception("Network unavailable.", cause)

    /** True when [t] or any wrapped cause is a connectivity failure. */
    fun isNetworkError(t: Throwable): Boolean {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 8) {
            if (current is java.io.IOException) return true
            if (current.javaClass.simpleName.contains("Network", ignoreCase = true)) return true
            current = current.cause
            depth++
        }
        return false
    }

    sealed class ConfigResult {
        data class Ok(val email: String) : ConfigResult()
        object NotConfigured : ConfigResult()
        object Offline : ConfigResult()
    }

    /**
     * The sign-in address. Configuration, not a secret - but it is served by
     * the backend so the hidden screen reveals nothing from the APK.
     */
    fun adminEmail(context: Context): String? = when (val result = fetchAdminConfig(context)) {
        is ConfigResult.Ok -> result.email
        else -> null
    }

    fun fetchAdminConfig(context: Context): ConfigResult {
        if (!isConfigured(context)) return ConfigResult.NotConfigured
        return try {
            val response = http("GET", "$baseUrl/v1/config")
            if (response.code !in 200..299) return ConfigResult.NotConfigured
            val address = JSONObject(response.body).optString("email")
            if (address.isBlank()) ConfigResult.NotConfigured else ConfigResult.Ok(address)
        } catch (t: Throwable) {
            Log.w(TAG, "config unavailable: ${t.message}")
            if (isNetworkError(t)) ConfigResult.Offline else ConfigResult.NotConfigured
        }
    }

    /**
     * Recomputes today's rollup before a dashboard read so a fresh upload is
     * visible immediately instead of after the next cron. Best effort: the cron
     * is the durable path, so a failure here only means slightly stale numbers.
     */
    fun refreshRollups(context: Context) {
        if (!isConfigured(context)) return
        try {
            val user = FirebaseAuth.getInstance().currentUser ?: return
            val idToken = Tasks.await(
                user.getIdToken(false), CALL_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS
            ).token
            val response = http(
                "POST",
                "$baseUrl/v1/rollup",
                headers = mapOf("Authorization" to "Bearer $idToken")
            )
            if (response.code !in 200..299) {
                Log.w(TAG, "rollup refresh returned ${response.code}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "rollup refresh failed: ${t.message}")
        }
    }

    /**
     * Pre-aggregated daily metrics for [from]..[to] (inclusive, UTC yyyy-MM-dd).
     *
     * Requires the signed-in admin's Firebase ID token. The Worker checks the
     * token AND the `admin` custom claim with Google; a local check alone would
     * be worthless because anyone can read the APK.
     */
    fun fetchMetrics(context: Context, from: String, to: String): List<JSONObject> {
        if (!isConfigured(context)) throw IllegalStateException("Backend is not configured.")
        val user = FirebaseAuth.getInstance().currentUser
            ?: throw NotAuthorizedException()

        try {
            var idToken = Tasks.await(
                user.getIdToken(false), CALL_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS
            ).token
            var response = http(
                "GET",
                "$baseUrl/v1/metrics?from=$from&to=$to",
                headers = mapOf("Authorization" to "Bearer $idToken")
            )
            if (response.code == 401) {
                // A revoked/expired token: force one refresh, then give up.
                idToken = Tasks.await(
                    user.getIdToken(true), CALL_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS
                ).token
                response = http(
                    "GET",
                    "$baseUrl/v1/metrics?from=$from&to=$to",
                    headers = mapOf("Authorization" to "Bearer $idToken")
                )
            }
            if (response.code == 401 || response.code == 403) {
                throw NotAuthorizedException()
            }
            if (response.code !in 200..299) {
                throw IllegalStateException("Metrics request failed (${response.code}).")
            }

            val days = JSONObject(response.body).optJSONArray("days") ?: JSONArray()
            val out = ArrayList<JSONObject>(days.length())
            for (i in 0 until days.length()) {
                days.optJSONObject(i)?.let { out.add(it) }
            }
            return out
        } catch (e: NotAuthorizedException) {
            throw e
        } catch (e: java.io.IOException) {
            throw NetworkException(e)
        } catch (e: Throwable) {
            if (isNetworkError(e)) throw NetworkException(e)
            throw e
        }
    }

    // -------------------------------------------------------------- admin auth

    sealed class SignInResult {
        object Ok : SignInResult()
        object NotConfigured : SignInResult()
        object NotAdmin : SignInResult()
        object BadCredentials : SignInResult()
        object Offline : SignInResult()
        data class Error(val message: String) : SignInResult()
    }

    /**
     * Blocking on purpose: called from a background dispatcher by the admin
     * screen, never from the main thread.
     *
     * A successful password is NOT enough. The ID token must carry the custom
     * claim `admin == true`; the Worker checks the same claim again with Google
     * for every dashboard read, so the client-side check only decides which
     * screen to show.
     */
    fun signIn(email: String, password: String): SignInResult {
        return try {
            val auth = FirebaseAuth.getInstance()
            val user = Tasks.await(
                auth.signInWithEmailAndPassword(email, password),
                CALL_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS
            ).user ?: return SignInResult.BadCredentials

            val token = Tasks.await(
                user.getIdToken(true), CALL_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS
            )
            val isAdmin = token.claims["admin"] == true
            if (!isAdmin) {
                auth.signOut()
                SignInResult.NotAdmin
            } else {
                SignInResult.Ok
            }
        } catch (e: com.google.firebase.auth.FirebaseAuthInvalidUserException) {
            SignInResult.BadCredentials
        } catch (e: com.google.firebase.auth.FirebaseAuthInvalidCredentialsException) {
            SignInResult.BadCredentials
        } catch (e: com.google.firebase.auth.FirebaseAuthException) {
            SignInResult.Error(e.message ?: "Sign-in failed")
        } catch (t: Throwable) {
            if (isNetworkError(t)) SignInResult.Offline
            else SignInResult.Error(t.message ?: "Sign-in failed")
        }
    }

    fun signOut() {
        try {
            FirebaseAuth.getInstance().signOut()
        } catch (t: Throwable) {
            Log.w(TAG, "signOut failed: ${t.message}")
        }
    }

    // ------------------------------------------------------------------- HTTP

    private data class HttpResponse(val code: Int, val body: String)

    /**
     * Minimal blocking HTTP. Native apps do not do CORS preflight, so the
     * custom headers need no browser workaround. Timeouts are short enough that
     * a dead endpoint cannot hold a WorkManager job hostage.
     */
    private fun http(
        method: String,
        url: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap()
    ): HttpResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.connectTimeout = CALL_TIMEOUT_MS
            connection.readTimeout = CALL_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.toByteArray().size)
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            HttpResponse(code, text)
        } finally {
            connection.disconnect()
        }
    }
}
