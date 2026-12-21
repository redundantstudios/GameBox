package com.redundantstudios.arcade.admin

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import com.redundantstudios.arcade.BuildConfig
import com.redundantstudios.arcade.R
import com.redundantstudios.arcade.analytics.AnalyticsBackend
import com.redundantstudios.arcade.ui.ThemedActivity
import java.util.concurrent.Executors

/**
 * Hidden sign-in.
 *
 * The tap gesture is only the doorway: this screen is the actual lock. The
 * password is sent to Firebase Authentication, never compared or stored on the
 * device, and a successful password is still not enough - the account must also
 * carry the `admin` custom claim, and the Worker re-checks that claim with
 * Google for every dashboard read.
 */
class AdminLoginActivity : ThemedActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private var email: String? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshot, no recents thumbnail of the sign-in screen.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        setContentView(R.layout.activity_admin_login)
        applyShellBackground()
        overridePendingTransition(0, 0)

        val password = findViewById<EditText>(R.id.passwordField)
        val status = findViewById<TextView>(R.id.signInStatus)
        val signIn = findViewById<View>(R.id.btnSignIn)
        val signInLabel = findViewById<TextView>(R.id.btnSignInLabel)
        val localPreview = findViewById<TextView>(R.id.btnLocalPreview)

        if (!AnalyticsBackend.isConfigured(this)) {
            status.visibility = View.VISIBLE
            status.text = getString(R.string.analytics_not_configured)
            signIn.isEnabled = false
            signIn.alpha = 0.5f
            if (BuildConfig.DEBUG) {
                localPreview.visibility = View.VISIBLE
                localPreview.setOnClickListener {
                    startActivity(Intent(this, AdminDashboardActivity::class.java).apply {
                        putExtra(AdminDashboardActivity.EXTRA_LOCAL_ONLY, true)
                    })
                }
            }
        } else {
            loadAccountEmail(status, signIn)
        }

        signIn.setOnClickListener {
            if (busy) return@setOnClickListener
            val value = password.text?.toString().orEmpty()
            if (value.isBlank()) return@setOnClickListener
            val address = email
            if (address == null) {
                status.visibility = View.VISIBLE
                status.text = getString(R.string.analytics_not_configured)
                return@setOnClickListener
            }

            busy = true
            signInLabel.text = getString(R.string.analytics_signing_in)
            status.visibility = View.GONE

            io.execute {
                val result = AnalyticsBackend.signIn(address, value)
                runOnUiThread {
                    busy = false
                    signInLabel.text = getString(R.string.analytics_sign_in)
                    when (result) {
                        is AnalyticsBackend.SignInResult.Ok -> {
                            password.text?.clear()
                            startActivity(
                                Intent(this, AdminDashboardActivity::class.java).apply {
                                    putExtra(AdminDashboardActivity.EXTRA_LOCAL_ONLY, false)
                                }
                            )
                            finish()
                        }
                        AnalyticsBackend.SignInResult.NotConfigured -> {
                            status.visibility = View.VISIBLE
                            status.text = getString(R.string.analytics_not_configured)
                            localPreview.visibility =
                                if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
                        }
                        // Wrong password and "not an admin" deliberately look
                        // identical: the screen must not confirm that an
                        // account exists.
                        AnalyticsBackend.SignInResult.BadCredentials,
                        AnalyticsBackend.SignInResult.NotAdmin -> {
                            status.visibility = View.VISIBLE
                            status.text = getString(R.string.analytics_failed)
                        }
                        is AnalyticsBackend.SignInResult.Error -> {
                            Log.w(TAG, "sign-in error: ${result.message}")
                            status.visibility = View.VISIBLE
                            status.text = getString(R.string.analytics_failed)
                        }
                        AnalyticsBackend.SignInResult.Offline -> {
                            status.visibility = View.VISIBLE
                            status.text = getString(R.string.analytics_error_offline)
                        }
                    }
                }
            }
        }
    }

    /**
     * The account address is configuration, not a secret, but it still does not
     * ship inside the APK: the Worker serves it from `GET /v1/config`. Without
     * it, finding this screen reveals nothing about which account to attack.
     */
    private fun loadAccountEmail(status: TextView, signIn: View) {
        io.execute {
            when (val config = AnalyticsBackend.fetchAdminConfig(this)) {
                is AnalyticsBackend.ConfigResult.Ok -> email = config.email
                AnalyticsBackend.ConfigResult.NotConfigured -> runOnUiThread {
                    status.visibility = View.VISIBLE
                    status.text = getString(R.string.analytics_not_configured)
                    signIn.isEnabled = false
                    signIn.alpha = 0.5f
                }
                AnalyticsBackend.ConfigResult.Offline -> runOnUiThread {
                    status.visibility = View.VISIBLE
                    status.text = getString(R.string.analytics_error_offline)
                    signIn.isEnabled = false
                    signIn.alpha = 0.5f
                }
            }
        }
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AdminLogin"

        /** Opens the hidden sign-in screen. Used only by the footer gesture. */
        fun intent(context: Context): Intent =
            Intent(context, AdminLoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
    }
}
