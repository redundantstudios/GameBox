package com.redundantstudios.arcade.admin

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.redundantstudios.arcade.R
import com.redundantstudios.arcade.analytics.AnalyticsBackend
import com.redundantstudios.arcade.ui.ThemedActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Hidden analytics dashboard.
 *
 * READ-ONLY, and about INSTALLATIONS. Every count on this screen is an
 * anonymous installation id that opened the app - not a verified person. A
 * reinstall or a cleared profile is a new installation, and the screen says so
 * rather than implying it knows its audience.
 *
 * What is deliberately absent: completion rate, abandonment rate, crash and ANR
 * numbers. Games do not report run results yet, and Android Vitals is the
 * authoritative source for stability.
 */
class AdminDashboardActivity : ThemedActivity() {

    private val io = Executors.newSingleThreadExecutor()

    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private var range: Metrics.Range = Metrics.Range.D7
    private var localOnly = false
    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        setContentView(R.layout.activity_admin_dashboard)
        applyShellBackground()
        overridePendingTransition(0, 0)

        localOnly = intent.getBooleanExtra(EXTRA_LOCAL_ONLY, false)
        content = findViewById(R.id.content)
        status = findViewById(R.id.dashboardStatus)

        findViewById<TextView>(R.id.btnRefresh).setOnClickListener { load() }
        findViewById<TextView>(R.id.btnSignOut).setOnClickListener {
            AnalyticsBackend.signOut()
            finish()
        }

        bindChip(findViewById(R.id.chipToday), Metrics.Range.TODAY)
        bindChip(findViewById(R.id.chip7), Metrics.Range.D7)
        bindChip(findViewById(R.id.chip30), Metrics.Range.D30)
        bindChip(findViewById(R.id.chip90), Metrics.Range.D90)

        load()
    }

    private fun bindChip(chip: TextView, value: Metrics.Range) {
        chip.setOnClickListener {
            if (range == value) return@setOnClickListener
            range = value
            paintChips()
            load()
        }
    }

    private fun paintChips() {
        val ids = listOf(
            R.id.chipToday to Metrics.Range.TODAY,
            R.id.chip7 to Metrics.Range.D7,
            R.id.chip30 to Metrics.Range.D30,
            R.id.chip90 to Metrics.Range.D90
        )
        ids.forEach { (id, value) ->
            val chip = findViewById<TextView>(id)
            val selected = value == range
            chip.background = pill(
                if (selected) color(R.color.brand_cta_fill) else color(R.color.studio_surface),
                if (selected) color(R.color.brand_cta_border) else color(R.color.studio_border),
                1.5f
            )
            chip.setTextColor(
                if (selected) color(R.color.brand_cta_text) else color(R.color.studio_on_surface)
            )
        }
    }

    // -------------------------------------------------------------------- load

    private fun load() {
        if (loading) return
        loading = true
        paintChips()
        status.text = getString(R.string.analytics_loading)
        status.visibility = View.VISIBLE

        val ctx = applicationContext
        val selected = range
        io.execute {
            val result = runCatching {
                AdminRepository.load(ctx, selected)
            }.getOrElse { AdminRepository.Load.Error(it.message ?: "Could not load metrics.") }

            runOnUiThread {
                loading = false
                when (result) {
                    is AdminRepository.Load.Ok -> render(result)
                    is AdminRepository.Load.Error -> {
                        status.text = result.message
                        status.visibility = View.VISIBLE
                        content.removeAllViews()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ render

    private fun render(result: AdminRepository.Load.Ok) {
        content.removeAllViews()

        val t = result.totals
        val onlyDevice = result.localOnly || localOnly

        if (result.days.isEmpty() && t.gameStarts == 0 && t.sessions == 0) {
            status.text = getString(R.string.analytics_empty)
            status.visibility = View.VISIBLE
        } else {
            status.text = if (onlyDevice) {
                getString(R.string.analytics_local_note)
            } else {
                getString(
                    R.string.analytics_updated,
                    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                )
            }
            status.visibility = View.VISIBLE
        }

        // ---- Active installations
        val kpiCard = card()
        kpiCard.addView(sectionTitle(getString(R.string.analytics_active_installs)))
        val kpiRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWidth()
        }
        val activeValue = if (range == Metrics.Range.TODAY) {
            t.peakActiveInstalls.toString()
        } else {
            // A range cannot add installations: the same phone is active on
            // several days. The honest figure is the daily average, and the
            // caption says so.
            Metrics.oneDecimal(t.avgActiveInstalls)
        }
        kpiRow.addView(
            kpi(
                activeValue,
                if (range == Metrics.Range.TODAY) getString(R.string.analytics_active_today)
                else getString(R.string.analytics_avg_daily)
            )
        )
        kpiRow.addView(kpi(t.sessions.toString(), getString(R.string.analytics_sessions)))
        kpiCard.addView(kpiRow)
        kpiCard.addView(caption(getString(R.string.analytics_active_installs_hint)))

        if (onlyDevice) {
            kpiCard.addView(caption(getString(R.string.analytics_local_badge)))
        } else {
            kpiCard.addView(caption(getString(R.string.analytics_cloud_badge)))
        }
        content.addView(kpiCard)

        // ---- Engagement
        val eng = card()
        eng.addView(sectionTitle(getString(R.string.analytics_engagement)))
        eng.addView(row(getString(R.string.analytics_game_starts), t.gameStarts.toString()))
        eng.addView(
            row(
                getString(R.string.analytics_games_per_session),
                Metrics.oneDecimal(t.avgGamesPerSession)
            )
        )
        eng.addView(
            row(
                getString(R.string.analytics_avg_session),
                Metrics.duration(t.avgSessionMs)
            )
        )
        eng.addView(
            row(
                getString(R.string.analytics_avg_game_time),
                Metrics.duration(t.avgGameMs)
            )
        )
        eng.addView(
            row(
                getString(R.string.analytics_new_installs),
                t.newInstalls.toString()
            )
        )
        eng.addView(
            row(
                getString(R.string.analytics_returning_installs),
                t.returningInstalls.toString()
            )
        )
        content.addView(eng)

        // ---- Top games
        val top = card()
        top.addView(sectionTitle(getString(R.string.analytics_top_games)))
        val ranked = t.games.take(10)
        if (ranked.isEmpty()) {
            top.addView(caption(getString(R.string.analytics_no_games)))
        } else {
            val max = ranked.first().starts.coerceAtLeast(1)
            ranked.forEachIndexed { index, game ->
                top.addView(
                    gameRow(
                        rank = index + 1,
                        title = game.gameId,
                        value = game.starts,
                        max = max,
                        detail = buildString {
                            append(Metrics.duration(game.avgMs))
                            append(" · ")
                            append(
                                String.format(Locale.US, "%.1f", game.avgPlayers)
                            )
                            append(" players")
                        }
                    )
                )
            }
        }
        content.addView(top)

        // ---- Categories
        val cats = card()
        cats.addView(sectionTitle(getString(R.string.analytics_by_category)))
        if (t.categories.isEmpty()) {
            cats.addView(caption(getString(R.string.analytics_no_games)))
        } else {
            val max = t.categories.first().second.coerceAtLeast(1)
            val sum = t.categories.sumOf { it.second }
            t.categories.forEach { (key, count) ->
                cats.addView(
                    gameRow(
                        rank = 0,
                        title = categoryLabel(key),
                        value = count,
                        max = max,
                        detail = Metrics.percent(count, sum)
                    )
                )
            }
        }
        content.addView(cats)

        // ---- How runs ended
        val ends = card()
        ends.addView(sectionTitle(getString(R.string.analytics_run_endings)))
        ends.addView(row(getString(R.string.analytics_ended_in_game), t.endedInGame.toString()))
        ends.addView(row(getString(R.string.analytics_ended_back), t.endedBack.toString()))
        ends.addView(row(getString(R.string.analytics_unknown_ends), t.unknownEnds.toString()))
        ends.addView(
            row(
                getString(R.string.analytics_completed),
                getString(R.string.analytics_completed_none)
            )
        )
        content.addView(ends)

        // ---- Retention
        val ret = card()
        ret.addView(sectionTitle(getString(R.string.analytics_retention)))
        if (t.retention.cohort1 + t.retention.cohort7 + t.retention.cohort30 == 0) {
            ret.addView(caption(getString(R.string.analytics_no_retention)))
        } else {
            ret.addView(
                retentionRow(
                    getString(R.string.analytics_d1),
                    Metrics.percent(t.retention.d1, t.retention.cohort1)
                )
            )
            ret.addView(
                retentionRow(
                    getString(R.string.analytics_d7),
                    Metrics.percent(t.retention.d7, t.retention.cohort7)
                )
            )
            ret.addView(
                retentionRow(
                    getString(R.string.analytics_d30),
                    Metrics.percent(t.retention.d30, t.retention.cohort30)
                )
            )
        }
        content.addView(ret)
    }

    // ------------------------------------------------------------------ widgets

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(color(R.color.studio_surface), color(R.color.studio_border), 18f, 2f)
        setPadding(dp(16), dp(14), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text.uppercase(Locale.getDefault())
        setTextColor(color(R.color.studio_border))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.06f
        setPadding(0, 0, 0, dp(6))
    }

    private fun caption(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(color(R.color.studio_border))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setPadding(0, dp(6), 0, 0)
    }

    private fun kpi(value: String, label: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        addView(TextView(context).apply {
            text = value
            setTextColor(color(R.color.studio_on_surface))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
        })
        addView(TextView(context).apply {
            text = label
            setTextColor(color(R.color.studio_border))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
    }

    private fun row(label: String, value: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
            addView(TextView(context).apply {
                text = label
                setTextColor(color(R.color.studio_on_surface))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            })
            addView(TextView(context).apply {
                text = value
                setTextColor(color(R.color.studio_on_surface))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
            })
        }

    private fun retentionRow(label: String, value: String): LinearLayout =
        row(label, value).apply { setPadding(0, dp(4), 0, dp(4)) }

    private fun gameRow(
        rank: Int,
        title: String,
        value: Int,
        max: Int,
        detail: String
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(6), 0, dp(6))

        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(context).apply {
            text = if (rank > 0) "$rank.  $title" else title
            setTextColor(color(R.color.studio_on_surface))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
        })
        head.addView(TextView(context).apply {
            text = value.toString()
            setTextColor(color(R.color.studio_on_surface))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        addView(head)

        val fraction = if (max <= 0) 0f else (value.toFloat() / max).coerceIn(0f, 1f)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
            addView(View(context).apply {
                setBackgroundColor(color(R.color.studio_primary))
                layoutParams = LinearLayout.LayoutParams(0, dp(7), fraction.coerceAtLeast(0.02f))
            })
            addView(View(context).apply {
                setBackgroundColor(color(R.color.studio_muted))
                layoutParams = LinearLayout.LayoutParams(0, dp(7), (1f - fraction).coerceAtLeast(0.02f))
            })
        })

        addView(TextView(context).apply {
            text = detail
            setTextColor(color(R.color.studio_border))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(3), 0, 0)
        })
    }

    // -------------------------------------------------------------------- utils

    private fun categoryLabel(key: String): String = when (key) {
        "1p" -> "1 player"
        "2p" -> "2 players"
        "3p" -> "3 players"
        "4p" -> "4 players"
        "5p" -> "5+ players"
        "party" -> "Party games"
        else -> key
    }

    private fun color(res: Int): Int = ContextCompat.getColor(this, res)

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun rounded(fill: Int, stroke: Int, radiusDp: Float, strokeDp: Float) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setStroke(dp(strokeDp.toInt()).coerceAtLeast(1), stroke)
        }

    private fun pill(fill: Int, stroke: Int, strokeDp: Float) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(strokeDp.toInt()).coerceAtLeast(1), stroke)
        }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_LOCAL_ONLY = "analytics_local_only"
        private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
