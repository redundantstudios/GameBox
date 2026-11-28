package com.redundantstudios.arcade.ads

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.RequestConfiguration
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd
import com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAdLoadCallback

class AdMobManager(private val activity: Activity) {
    private val TAG = "AdMobManager"

    // LIVE AdMob unit IDs (app ca-app-pub-9565881819222312).
    // These were Google's public TEST ids until this change. Shipping a bundle
    // with test ids serves no real ads and earns nothing, so they are now the
    // real units for this AdMob application.
    //
    // Kept in one place so they can be swapped or reverted in a single edit.
    /* DEV vs LIVE.
       Debug builds use Google's public TEST units, which always serve sample
       ads. Live units only serve to authorised devices, so on a dev phone every
       request came back "code=3 / No fill" and ads looked dead in every game.
       Release builds use the real units. The app id itself is split the same
       way in app/build.gradle (manifestPlaceholders). */
    private val isDebug = com.redundantstudios.arcade.BuildConfig.DEBUG

    /* The rewarded unit is a REWARDED INTERSTITIAL, so the test unit must be
       Google's rewarded-INTERSTITIAL sample, not the plain rewarded one.
       ca-app-pub-3940256099942544/5224354917 is the plain rewarded sample and
       the SDK rejects it for this format (the load came back as a format
       mismatch, which is why Continue never showed an ad and fell through to
       its failure path).
         5224354917 = Rewarded            -> WRONG format here
         5354046379 = Rewarded interstitial -> correct
       Release keeps the live rewarded-interstitial unit. */
    private val rewardedUnitId =
        if (isDebug) "ca-app-pub-3940256099942544/5354046379"
        else "ca-app-pub-9565881819222312/9051900990"

    private val interstitialUnitId =
        if (isDebug) "ca-app-pub-3940256099942544/1033173712"
        else "ca-app-pub-9565881819222312/1364982660"

    private val bannerUnitId =
        if (isDebug) "ca-app-pub-3940256099942544/6300978111"
        else "ca-app-pub-9565881819222312/7621425947"

    /**
     * Unit for a strip that stands on its END (the RIGHT edge).
     *
     * A vertical strip cannot use a banner unit: 6300978111 is a 320x50 BANNER
     * unit and asking it for a rectangle is a format mismatch the SDK refuses,
     * so the strip would simply never fill. 6300978112 is Google's MEDIUM
     * RECTANGLE sample, which is the format that fits a strip this shape.
     *
     * Release keeps the banner unit until a matching MRECT unit exists in the
     * AdMob console - a live strip needs one of its own, not a reused banner id.
     */
    private val mrectUnitId =
        if (isDebug) "ca-app-pub-3940256099942544/6300978112"
        else "ca-app-pub-9565881819222312/8702711494"

    /**
     * The slot a strip standing on its end occupies, in dp.
     *
     * A BANNER unit is 320x50. Turned on its side that is 50 wide and 320 tall,
     * which is the narrow column this needs - a MEDIUM_RECTANGLE (300x250) is
     * nearly as wide as the potted-ball column it sits beside, which is the
     * whole reason that was the wrong format.
     *
     * Asked for as a CUSTOM size rather than by rotating the view: rotation is
     * visual only and does not change how the view is measured, so a rotated
     * AdView would still lay itself out at 320x50 and be squeezed into a 50dp
     * slot - exactly the empty container this replaced.
     */
    private val VERTICAL_STRIP_WIDTH_DP = 50
    private val VERTICAL_STRIP_HEIGHT_DP = 320

    /**
     * Marks this device as an AdMob TEST device in debug builds.
     *
     * WHY THIS EXISTS: every request was coming back
     *   AdMobManager: Interstitial failed: code=3 ... message=No fill
     * on a phone that was online and VALIDATED. The app is registered with its
     * real AdMob app id and these are its real units, but the device is not an
     * authorised test device, so Google's servers decline to serve anything to
     * it. That is why ads looked dead in EVERY game at once - the call sites
     * were all correct, the SDK was simply never allowed to return an ad.
     *
     * Registering the device makes Google's own sample ads serve, so the ad path
     * is genuinely exercised while developing instead of silently no-filling.
     * Debug builds only: a release build keeps live traffic on the real units.
     */
    private fun registerTestDeviceIfDebug() {
        if (!com.redundantstudios.arcade.BuildConfig.DEBUG) return
        try {
            val id = android.provider.Settings.Secure.getString(
                activity.contentResolver, android.provider.Settings.Secure.ANDROID_ID
            )
            if (id.isNullOrBlank()) {
                Log.w(TAG, "No ANDROID_ID - cannot register this device as a test device")
                return
            }
            MobileAds.setRequestConfiguration(
                RequestConfiguration.Builder().setTestDeviceIds(listOf(id)).build()
            )
            Log.d(TAG, "Registered this device as an AdMob test device (debug build)")
        } catch (e: Exception) {
            Log.w(TAG, "Test-device registration failed: " + e.message)
        }
    }

    init {
        /* Runs at construction, i.e. before GameActivity issues its first
           rewarded/interstitial load. Registering from inside loadRewardedAd()
           was too late: the first interstitial request went out unregistered
           and came back "No fill" before the registration had happened. */
        registerTestDeviceIfDebug()
    }

    /**
     * The ad request every load below uses. Kept in one place so the test-device
     * setting and any future request-level options stay consistent.
     */
    private fun request(): AdRequest = AdRequest.Builder().build()

    // Rewarded
    /* TWO SLOTS. Fetching a rewarded ad takes several seconds, and loading the
       replacement only after the previous ad was dismissed meant the NEXT
       Continue tap sat on "LOADING AD..." for 5-10s. Now one ad is kept ready
       while the other is on screen: the slot is refilled the moment an ad is
       taken to be shown, so a tap almost always finds an ad already cached. */
    private var rewardedAd: RewardedInterstitialAd? = null
    private var rewardedBackup: RewardedInterstitialAd? = null
    private var isRewardedLoading = false

    // A rewarded request can arrive before the ad finished loading (the game
    // preloads asynchronously). Silently doing nothing there is exactly the bug
    // that made "watch ad for +1 undo / +1 erase" look dead: the game closed its
    // offer popover, no ad ever appeared and no callback ever came back. So we
    // remember the callbacks, show the ad the moment it arrives, and - if it
    // never arrives - release the game's waiting UI with an explicit
    // "unavailable" result it can show a message for.
    private class PendingReward(
        val onReward: () -> Unit,
        val onClosed: () -> Unit,
        val onUnavailable: () -> Unit
    )

    private var pendingReward: PendingReward? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingTimeoutRunnable = Runnable { failPendingReward("timed out waiting for the ad") }

    /** Releases a queued request that never got an ad, so no game hangs forever. */
    private fun failPendingReward(reason: String) {
        if (destroyed) return
        val queued = pendingReward ?: return
        pendingReward = null
        mainHandler.removeCallbacks(pendingTimeoutRunnable)
        Log.w(TAG, "Rewarded ad unavailable ($reason) - telling the game")
        activity.runOnUiThread { queued.onUnavailable() }
    }

    // Interstitial
    private var interstitialAd: InterstitialAd? = null
    private var isInterstitialLoading = false
    private var lastInterstitialTime = 0L

    /**
     * Minimum gap between two interstitials from the same game screen.
     *
     * Only long enough to stop a single tap registering twice. Every trigger
     * point is a deliberate tap on a game-over button, so a longer window would
     * only swallow ads the player explicitly asked for (see
     * showInterstitialInternal).
     */
    private val MIN_INTERSTITIAL_GAP_MS = 2500L

    /* A request that arrived before the ad was cached. It is held and shown the
       moment the load completes, so the first ad of a session is not lost to a
       race between "player tapped" and "SDK finished loading" - that race is
       exactly why no ad was appearing. */
    private var queuedInterstitial: (() -> Unit)? = null
    /* A queued request waits for the in-flight load. 6s was shorter than a
       normal ad fetch on a slow connection, so the request was released as
       "done" moments before the ad arrived - the player saw nothing and the
       180s policy gap was restarted. A longer net only delays the callback in
       the genuine no-fill case; the game is not blocked on it. */
    private val QUEUED_INTERSTITIAL_TIMEOUT_MS = 20000L
    private val queuedInterstitialTimeout = Runnable {
        val queued = queuedInterstitial ?: return@Runnable
        queuedInterstitial = null
        Log.w(TAG, "Queued interstitial never arrived - releasing the game")
        queued()
    }

    /* How long a queued rewarded request waits for the ad before giving up.

       This used to be 7s, and that was the cause of "the first balloon works,
       the rest don't": a rewarded-interstitial fetch that took 8s was declared a
       FAILURE, the game was told 'unavailable' and awarded nothing, and the ad
       that landed a second later had nobody waiting for it. The timeout is now
       only a safety net against a request that never resolves at all. */
    private val pendingTimeoutMs = 30000L

    /* A failed fetch is retried a few times with a growing gap instead of being
       written off. "No fill" is often momentary, and without a retry the next
       tap has nothing cached either - which is exactly the pattern reported. */
    private var rewardedLoadRetries = 0
    private val MAX_REWARDED_LOAD_RETRIES = 3
    private val rewardedRetryRunnable = Runnable { loadRewardedAd() }

    /**
     * True once the screen that owns this manager is gone. An ad load resolves
     * asynchronously, so a load started just before the game closed can call
     * back afterwards; every entry point checks this so no callback ever
     * touches a dead Activity.
     */
    @Volatile
    private var destroyed = false

    fun loadRewardedAd() {
        if (destroyed || isRewardedLoading) return
        if (rewardedAd != null && rewardedBackup != null) return
        isRewardedLoading = true
        val adRequest = request()
        /* REWARDED INTERSTITIAL - not a plain Rewarded ad.
           The AdMob unit ca-app-pub-9565881819222312/9051900990 was created as a
           REWARDED INTERSTITIAL unit. Loading it with RewardedAd.load() is a
           format mismatch and the SDK rejects it outright: every request came
           back "Ad unit doesn't match format", so this unit could never serve.
           RewardedInterstitialAd is the API that matches this unit's type. */
        RewardedInterstitialAd.load(activity, rewardedUnitId,
            adRequest, object : RewardedInterstitialAdLoadCallback() {
                override fun onAdFailedToLoad(adError: LoadAdError) {
                    Log.e(TAG, describe("RewardedInterstitial", adError))
                    isRewardedLoading = false
                    rewardedAd = null
                    // Anyone already waiting on a tap must not be left hanging.
                    failPendingReward("load failed: ${adError.code}")
                    // Try again shortly. No fill and transient network errors are
                    // usually momentary; giving up on the first one left the next
                    // tap with no ad cached either.
                    if (!destroyed && rewardedLoadRetries < MAX_REWARDED_LOAD_RETRIES) {
                        rewardedLoadRetries++
                        val backoff = 1500L * rewardedLoadRetries
                        Log.d(TAG, "Retrying rewarded load in ${backoff}ms (attempt $rewardedLoadRetries)")
                        mainHandler.removeCallbacks(rewardedRetryRunnable)
                        mainHandler.postDelayed(rewardedRetryRunnable, backoff)
                    }
                }
                override fun onAdLoaded(ad: RewardedInterstitialAd) {
                    Log.d(TAG, "Rewarded ad loaded successfully")
                    isRewardedLoading = false
                    rewardedLoadRetries = 0
                    /* Back-fill the empty slot, not always the primary one: a
                       tap may have already taken the ad that was cached. */
                    if (rewardedAd == null) rewardedAd = ad
                    else if (rewardedBackup == null) rewardedBackup = ad
                    // A tap arrived while we were fetching: honour it now.
                    val queued = pendingReward
                    if (queued != null) {
                        pendingReward = null
                        mainHandler.removeCallbacks(pendingTimeoutRunnable)
                        Log.d(TAG, "Showing rewarded ad for the queued request")
                        showRewardedInternal(queued.onReward, queued.onClosed, queued.onUnavailable)
                    }
                    // Prefetch the second slot so the next tap never waits.
                    loadRewardedAd()
                }
            })
    }

    /**
     * NOTE: games call this through the WebView @JavascriptInterface bridge, which
     * runs on a background thread. AdMob's show() throws
     * "java.lang.IllegalStateException: #008 Must be called on the main UI thread",
     * which silently killed every rewarded ad (and therefore every theme unlock).
     * Everything below is marshalled onto the UI thread.
     */
    fun showRewardedAd(
        onRewardEarned: () -> Unit,
        onAdClosed: () -> Unit,
        onAdUnavailable: () -> Unit = onAdClosed
    ) {
        if (destroyed) return
        activity.runOnUiThread { showRewardedInternal(onRewardEarned, onAdClosed, onAdUnavailable) }
    }

    private fun showRewardedInternal(
        onRewardEarned: () -> Unit,
        onAdClosed: () -> Unit,
        onAdUnavailable: () -> Unit
    ) {
        if (destroyed) return
        // A game screen that is already leaving cannot show an ad; presenting
        // one here is what throws on some OEM builds.
        if (!activityAlive()) return
        /* Prefer the primary slot, but a cached backup is just as good - the
           player tapped, so show whatever is ready instead of fetching. */
        val ad = rewardedAd ?: rewardedBackup
        if (ad == null) {
            Log.w(TAG, "Rewarded ad not loaded yet - queuing the request")
            pendingReward = PendingReward(onRewardEarned, onAdClosed, onUnavailable = onAdUnavailable)
            mainHandler.removeCallbacks(pendingTimeoutRunnable)
            mainHandler.postDelayed(pendingTimeoutRunnable, pendingTimeoutMs)
            loadRewardedAd()
            return
        }
        if (ad === rewardedAd) rewardedAd = null else rewardedBackup = null
        /* Start fetching the replacement NOW, while this ad is being watched,
           so the next Continue tap is instant instead of waiting for a load
           that only began when this ad was dismissed. */
        loadRewardedAd()
        // Register the callback BEFORE show(), otherwise early events are missed.
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
                // Cross-dissolve into the ad instead of a hard activity cut.
                fadeIntoAd()
            }
            override fun onAdDismissedFullScreenContent() {
                Log.d(TAG, "Rewarded ad dismissed")
                // ...and cross-dissolve back into the game.
                fadeIntoAd()
                loadRewardedAd()
                onAdClosed()
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                Log.e(TAG, "Rewarded ad failed to show: ${error.message}")
                loadRewardedAd()
                // The player never saw an ad, so this is "unavailable", not "closed".
                onAdUnavailable()
            }
        }
        try {
            ad.show(activity) { reward ->
                Log.d(TAG, "User earned reward: ${reward.amount} ${reward.type}")
                onRewardEarned()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Rewarded show failed: ${e.message}")
            loadRewardedAd()
            onAdUnavailable()
        }
    }

    /**
     * Turns an AdMob load failure into a single readable line.
     *
     * "No fill" on its own is nearly useless for diagnosis - the same message
     * covers a brand-new ad unit with no inventory, a paused unit, a targeting
     * mismatch, or a consent problem. The numeric error code and the response
     * id are exactly what AdMob support asks for when investigating, and
     * neither was being logged, so every distinct failure looked identical.
     */
    private fun describe(format: String, error: LoadAdError): String {
        return "$format failed: code=${error.code} domain=${error.domain} " +
                "message=${error.message} responseId=${error.responseInfo?.responseId}"
    }

    private val MAX_INTERSTITIAL_LOAD_RETRIES = 3
    private var interstitialLoadRetries = 0
    private val interstitialRetryRunnable = Runnable { loadInterstitialAd() }

    fun loadInterstitialAd() {
        if (destroyed || isInterstitialLoading || interstitialAd != null) return
        isInterstitialLoading = true
        val adRequest = request()
        InterstitialAd.load(activity, interstitialUnitId,
            adRequest, object : InterstitialAdLoadCallback() {
                override fun onAdFailedToLoad(adError: LoadAdError) {
                    Log.e(TAG, describe("Interstitial", adError))
                    isInterstitialLoading = false
                    interstitialAd = null
                    // Release a queued request with a clear log, so a network
                    // problem is visible instead of looking like a dead button.
                    queuedInterstitial?.let { queued ->
                        queuedInterstitial = null
                        mainHandler.removeCallbacks(queuedInterstitialTimeout)
                        queued()
                    }
                    // Retry, like the rewarded load already does. Without this a
                    // single early "No fill" - which is normal, the first request
                    // often beats the ad inventory - left the interstitial dead
                    // for the WHOLE session, so Play Again / Home never showed
                    // anything even though the same unit works moments later.
                    if (!destroyed && interstitialLoadRetries < MAX_INTERSTITIAL_LOAD_RETRIES) {
                        interstitialLoadRetries++
                        val backoff = 1500L * interstitialLoadRetries
                        Log.d(TAG, "Retrying interstitial load in ${backoff}ms (attempt $interstitialLoadRetries)")
                        mainHandler.removeCallbacks(interstitialRetryRunnable)
                        mainHandler.postDelayed(interstitialRetryRunnable, backoff)
                    }
                }
                override fun onAdLoaded(ad: InterstitialAd) {
                    Log.d(TAG, "Interstitial ad loaded successfully")
                    isInterstitialLoading = false
                    interstitialLoadRetries = 0
                    interstitialAd = ad
                    // A request that was waiting for exactly this ad: show it now.
                    val queued = queuedInterstitial
                    if (queued != null) {
                        queuedInterstitial = null
                        mainHandler.removeCallbacks(queuedInterstitialTimeout)
                        lastInterstitialTime = System.currentTimeMillis()
                        showLoadedInterstitial(ad, queued)
                    }
                }
            })
    }

    fun showInterstitialAd(onAdClosed: () -> Unit) {
        if (destroyed) return
        // Same threading rule as rewarded ads: show() must run on the UI thread.
        activity.runOnUiThread { showInterstitialInternal(onAdClosed) }
    }

    private fun showInterstitialInternal(onAdClosed: () -> Unit) {
        if (!activityAlive()) return
        val now = System.currentTimeMillis()
        val timeSinceLast = now - lastInterstitialTime

        /* DOUBLE-TAP GUARD ONLY.
           The real frequency cap (180s, one per session, never on exit, none on
           a first session) lives in AdPolicy and is checked by GameActivity
           BEFORE this method is reached. What is left here is just enough to
           stop one tap registering twice - a double-tap, or a game with two
           call sites firing in the same gesture. This used to be the entire
           policy at 2500ms, which is why a player could be shown an ad every
           few seconds and why "Play Again" showed one while "Home" seconds
           later silently did not. */
        if (timeSinceLast < MIN_INTERSTITIAL_GAP_MS) {
            Log.d(TAG, "Interstitial suppressed: same-tap guard (${timeSinceLast}ms ago)")
            onAdClosed()
            return
        }

        val ad = interstitialAd
        if (ad == null) {
            /* No ad cached yet. Preloading starts when the game opens, so this
               normally means the very first request beat the load. Show it as
               soon as it arrives rather than dropping the request. */
            Log.w(TAG, "Interstitial not loaded yet - queuing the request")
            queuedInterstitial = onAdClosed
            loadInterstitialAd()
            // Do not call onAdClosed here: the game is waiting on us, and it
            // advances when the ad actually shows. A 6s cap stops it hanging
            // forever if the network never delivers one.
            mainHandler.removeCallbacks(queuedInterstitialTimeout)
            mainHandler.postDelayed(queuedInterstitialTimeout, QUEUED_INTERSTITIAL_TIMEOUT_MS)
            return
        }
        interstitialAd = null
        lastInterstitialTime = System.currentTimeMillis()
        showLoadedInterstitial(ad, onAdClosed)
    }

    /**
     * Shows a loaded interstitial and wires the dismiss / fail paths.
     *
     * Extracted so the "request arrived after the load finished" and "request
     * arrived before it finished" paths share ONE implementation. As two copies
     * they could drift, and one would quietly do nothing - which is how the
     * first ad of a session went missing.
     */
    private fun showLoadedInterstitial(ad: InterstitialAd, onAdClosed: () -> Unit) {
        if (destroyed) {
            onAdClosed()
            return
        }
        if (!activityAlive()) return
        // Register the callback BEFORE show(), otherwise early events are missed.
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
                /* THE one true "an interstitial was shown" signal. Recording
                   it anywhere later (or on a suppression path) resets the
                   frequency gap for an ad the player never saw. */
                AdPolicy.onInterstitialShown()
                fadeIntoAd()
            }
            override fun onAdDismissedFullScreenContent() {
                Log.d(TAG, "Interstitial ad dismissed")
                fadeIntoAd()
                loadInterstitialAd()
                onAdClosed()
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                Log.e(TAG, "Interstitial ad failed to show: ${error.message}")
                loadInterstitialAd()
                onAdClosed()
            }
        }
        try {
            ad.show(activity)
        } catch (e: Throwable) {
            // The SDK refuses to present into a window that is going away.
            Log.w(TAG, "Interstitial show failed: ${e.message}")
            loadInterstitialAd()
            onAdClosed()
        }
    }

    /**
     * True while this manager may still present UI on its screen.
     *
     * Ad load callbacks arrive asynchronously, often after the player has
     * already left the game, so "the SDK called us" is not the same as "there
     * is still a window to put an ad in".
     */
    private fun activityAlive(): Boolean =
        !destroyed && !activity.isFinishing && !activity.isDestroyed

    /** The cross-dissolve into a full-screen ad; best-effort by design. */
    private fun fadeIntoAd() {
        if (!activityAlive()) return
        try {
            activity.overridePendingTransition(
                com.redundantstudios.arcade.R.anim.ad_fade_in,
                com.redundantstudios.arcade.R.anim.ad_fade_out
            )
        } catch (e: Throwable) {
            Log.w(TAG, "ad transition skipped: ${e.message}")
        }
    }

    /**
     * Hand-back for everything this manager asked the SDK for.
     *
     * Called once the game screen is gone (see `GameActivity.releaseSurface`).
     * Without it, every open/close cycle left the rewarded and interstitial
     * objects the SDK was holding on the SDK's behalf, and a few cycles of that
     * is what turned into the shell and the running game stuttering.
     *
     * Runs on the UI thread (the screen's teardown).
     */
    fun destroy() {
        destroyed = true
        mainHandler.removeCallbacks(pendingTimeoutRunnable)
        pendingReward = null
        rewardedAd = null
        interstitialAd = null
        destroyBanner()
    }

    /* ===== BANNER SUPPORT =====
   The banner lives in the game's own LinearLayout: GameActivity adds a
   zero-content spacer on the edge the game's manifest asked for, and the first
   showBanner() swaps that spacer for a real AdView which then stays in the
   layout for the rest of the game and is only shown and hidden. The swap
   happens EXACTLY ONCE - re-deriving the insertion point on every show is what
   used to break, because after the first swap the spacer is no longer a child
   and indexOfChild returns -1. */
    private var bannerAdView: com.google.android.gms.ads.AdView? = null
    private var bannerPlaceholder: android.view.View? = null

    /**
     * True when the strip floats OVER the game instead of reserving space.
     *
     * An overlay must not appear until there is something to show: it covers the
     * game rather than sitting beside it, so an empty strip is a blank bar drawn
     * on top of the world while the request is still in flight. So in overlay
     * mode the view stays GONE through showBanner() and only becomes VISIBLE from
     * onAdLoaded.
     */
    private var bannerOverlay = false

    /** True once an ad has actually arrived, so show() does not re-request. */
    private var bannerHasAd = false

    /** True when the strip stands on its end (RIGHT edge) and wants a rectangle. */
    private var bannerVertical = false

    fun setBannerVertical(vertical: Boolean) {
        bannerVertical = vertical
    }

    fun setBannerOverlay(overlay: Boolean) {
        bannerOverlay = overlay
    }

    /**
     * The colour the strip wears where no ad artwork covers it.
     *
     * Supplied by GameActivity from the game's own palette, because a banner
     * that has not filled yet must read as part of the game rather than as a
     * hole in it.
     */
    private var bannerBackdrop: Int = Color.BLACK

    fun setBannerPlaceholder(placeholder: android.view.View?) {
        bannerPlaceholder = placeholder
    }

    /** The game's own colour, so an unfilled strip is not a foreign block. */
    fun setBannerBackdrop(color: Int) {
        bannerBackdrop = color
        bannerPlaceholder?.setBackgroundColor(color)
        /* The SDK wraps the ad in its own FrameLayout and paints that too, so
           recolouring the AdView alone left the old theme's colour inside it
           when a game changed theme after the ad had loaded. Repaint the whole
           strip, exactly as onAdLoaded does. */
        bannerAdView?.let { paintStrip(it) }
    }

    /**
     * Clears the background the Google SDK paints on the AdView's own children.
     *
     * WHY THIS IS NEEDED AT ALL
     * setBackgroundColor on the AdView is not enough. The SDK wraps the ad in
     * its own FrameLayout and paints that white, so the strip stayed white even
     * though the view we touched was transparent - the colour was one level
     * down, and it only exists once the ad has actually loaded, which is why it
     * came back looking correct for a moment and white afterwards.
     */
    private fun paintStrip(view: android.view.View) {
        view.setBackgroundColor(bannerBackdrop)
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) view.getChildAt(i)?.let { paintStrip(it) }
        }
    }

    /**
     * Replaces the spacer with an AdView the first time it is needed, then keeps
     * returning that same view. Null when there is nowhere to put it.
     */
    private fun ensureBannerView(): com.google.android.gms.ads.AdView? {
        bannerAdView?.let { return it }
        val placeholder = bannerPlaceholder ?: run {
            Log.w(TAG, "banner: no placeholder registered")
            return null
        }
        val parent = placeholder.parent as? ViewGroup ?: run {
            Log.w(TAG, "banner: placeholder has no ViewGroup parent")
            return null
        }
        val index = parent.indexOfChild(placeholder)
        Log.d(TAG, "banner: swapping spacer at index=$index of ${parent.childCount}")
        if (index < 0) return null
        val lp = placeholder.layoutParams
        val ad = com.google.android.gms.ads.AdView(activity).apply {
            /* A strip on its end is a BANNER unit asked for as a tall custom
               size. It stays on the banner unit - the rectangle unit came back
               "publisher data not found" on this app, so it never filled at all. */
            adUnitId = bannerUnitId
            setAdSize(
                if (bannerVertical) com.google.android.gms.ads.AdSize(
                    VERTICAL_STRIP_WIDTH_DP, VERTICAL_STRIP_HEIGHT_DP
                )
                else com.google.android.gms.ads.AdSize.BANNER
            )
            setBackgroundColor(bannerBackdrop)
            visibility = android.view.View.GONE
            setAdListener(object : com.google.android.gms.ads.AdListener() {
                override fun onAdLoaded() {
                    /* Logged because only the failure path used to speak. With a
                       silent success there was no way to tell "the ad arrived but
                       the strip is collapsed" apart from "no ad ever arrived". */
                    Log.d(TAG, "Banner loaded: ${adSize?.width}x${adSize?.height}")
                    // The SDK has just built its container, so this is the first
                    // moment there is anything to recolour.
                    paintStrip(this@apply)
                    bannerHasAd = true
                    // In overlay mode this is also the first moment there is
                    // anything worth showing, so the strip appears here rather
                    // than the instant it was asked for.
                    if (bannerOverlay) this@apply.visibility = android.view.View.VISIBLE
                }
                override fun onAdFailedToLoad(error: LoadAdError) {
                    bannerHasAd = false
                    Log.e(TAG, "Banner failed to load: code=${error.code} ${error.message}")
                    paintStrip(this@apply)
                }
            })
        }
        parent.removeViewAt(index)
        parent.addView(ad, index, lp)
        bannerAdView = ad
        return ad
    }

    /** Height the banner slot had before it was collapsed, or -1 if it is not collapsed. */
    private var bannerSlotHeight = -1

    /** Takes the reserved row down to nothing so the screen shows no container. */
    private fun collapseBannerSlot() {
        if (bannerOverlay) return          /* an overlay reserves nothing */
        if (bannerSlotHeight >= 0) return  /* already collapsed */
        /* The ATTACHED view, not the placeholder. ensureBannerView() removes the
           placeholder from the hierarchy and hands its LayoutParams to the ad
           view, so collapsing the placeholder resized nothing the player could
           see - and the strip stayed collapsed after a restore because nothing
           ever asked the real parent to lay out again. */
        val view = bannerAdView ?: bannerPlaceholder ?: return
        val parent = view.parent as? android.view.ViewGroup ?: return
        val lp = view.layoutParams ?: return
        bannerSlotHeight = lp.height
        lp.height = 0
        view.layoutParams = lp
        parent.requestLayout()
    }

    /** Puts the reserved row back for the screens that do show the strip. */
    private fun restoreBannerSlot() {
        if (bannerOverlay || bannerSlotHeight < 0) return
        val view = bannerAdView ?: bannerPlaceholder ?: return
        val parent = view.parent as? android.view.ViewGroup ?: return
        val lp = view.layoutParams ?: return
        lp.height = bannerSlotHeight
        bannerSlotHeight = -1
        view.layoutParams = lp
        parent.requestLayout()
    }

    fun showBanner() {
        if (destroyed) return
        /* Restore FIRST, before anything that can return early. If the slot was
           collapsed by a hide and this bailed out before putting it back, the
           screen kept a zero-height container and the strip could never come
           back - which is exactly "the banner is not there at all". */
        restoreBannerSlot()
        val ad = ensureBannerView() ?: return
        // An overlay stays hidden until onAdLoaded, so the request can go out
        // without a blank bar appearing over the game.
        if (!bannerOverlay && ad.visibility != android.view.View.VISIBLE) {
            ad.visibility = android.view.View.VISIBLE
        }
        // Paint again on show too: a previous load may have left children behind.
        paintStrip(ad)
        /* Only ask for an ad when there is not one already in hand. This used to
           request on every show, so pausing and resuming - or anything else that
           shows the strip more than once - started a fresh network request each
           time, and that setup runs on the UI thread. The hitch repeated for the
           whole run instead of happening once. */
        if (!bannerHasAd) ad.loadAd(request())
    }

    fun hideBanner() {
        /* Collapse before the early return for the same reason: the container
           has to go whether or not an ad has ever been created. */
        collapseBannerSlot()
        val ad = bannerAdView ?: return
        /* Collapse the slot, not just the ad.
           Hiding the ad alone left the container standing: a reserved, painted
           bar on every screen of the game, menus included, even though the game
           only ever asked for it on the game screen. Collapsing it to nothing
           means a screen that is not showing the strip has no container at all.
           Games hide the strip on a screen CHANGE, not mid-play, so the strip
           reappearing when play starts does not jolt a running canvas. */
        collapseBannerSlot()
        ad.visibility = if (bannerOverlay) android.view.View.GONE
                        else android.view.View.INVISIBLE
    }

    /**
     * Creates the AdView and asks for an ad WITHOUT showing it.
     *
     * WHY: the strip's first request used to go out at the moment the player
     * started a run, so the ad was still arriving while they were already
     * playing - and loadAd's first setup runs on the UI thread, which showed up
     * as a hitch right at the start of a run. Starting the request when the game
     * opens moves that cost to a moment when nothing is happening yet, and by
     * the time play begins the ad is usually already there.
     */
    fun preloadBanner() {
        if (destroyed) return
        val ad = ensureBannerView() ?: return
        ad.loadAd(request())
    }

    fun destroyBanner() {
        val ad = bannerAdView ?: return
        (ad.parent as? ViewGroup)?.removeView(ad)
        ad.destroy()
        bannerAdView = null
    }
}
