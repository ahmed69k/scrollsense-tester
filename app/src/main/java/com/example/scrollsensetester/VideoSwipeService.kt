package com.example.scrollsensetester

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import kotlin.math.abs

/**
 * Detects the swipe from one video to the next in short-video feeds (TikTok, Reels, Shorts, ...).
 *
 * A swipe produces a burst of TYPE_VIEW_SCROLLED events from a (nearly) full-screen scrolling view.
 * The burst is over when no scroll event arrived for [BURST_END_MS]; then we decide whether the feed
 * moved to another item:
 *  1. item index (fromIndex) changed            -> "index"  (most reliable: RecyclerView / ViewPager2)
 *  2. scrolled >= [MIN_SCROLL_FRACTION] screen   -> "delta"
 *  3. the app reports neither                    -> "burst"  (every big vertical scroll burst counts)
 * The video boundary is placed at the START of the burst, so frames of the next video never end up in
 * the previous video's last window.
 *
 * Events from small views (comment sheets, carousels) and horizontal scrolls are ignored. Nothing is
 * done while no tester session is running. Every decision is logged under the tag "Swipe".
 */
class VideoSwipeService : AccessibilityService() {

    companion object {
        private const val TAG = "Swipe"
        private const val BURST_END_MS = 450L
        private const val MIN_VIEW_HEIGHT = 0.6f      // of the screen height
        private const val MIN_VIEW_WIDTH = 0.8f       // of the screen width
        private const val MIN_SCROLL_FRACTION = 0.4f  // of the screen height
        /** Where the pause tap lands: centre of the video, away from the side buttons and the caption. */
        private const val TAP_X = 0.5f
        private const val TAP_Y = 0.42f
        /** Give up waiting for the pause tap after this (the popup opens anyway). */
        private const val TAP_TIMEOUT_MS = 600L
        /** Time for the popup window to be gone before the resume tap, so the tap reaches the feed. */
        private const val RESUME_DELAY_MS = 300L
        /** Reminder notification while the phone is unlocked and the session is off. */
        private const val REMINDER_EVERY_MS = 15 * 60 * 1000L

        /** The running service, for pausing / resuming the feed around the popup. */
        @Volatile private var instance: VideoSwipeService? = null

        /**
         * Pauses the video in [pkg] with a single tap on it (TikTok, Reels, Shorts and Facebook reels all
         * pause on a tap), then calls [then] on the main thread with true if the tap was performed. Call
         * before the popup opens: the popup window would catch the tap. Without the service / the gesture
         * permission, [then] runs at once with false.
         */
        fun pauseFeed(pkg: String, then: (paused: Boolean) -> Unit) {
            val s = instance
            if (s == null) { Log.w(TAG, "pause: service not running"); then(false); return }
            s.pause(pkg, then)
        }

        /** Resumes the video paused by [pauseFeed] (a second tap), after the popup is gone. */
        fun resumeFeed() { instance?.resume() }

        /** True if the user enabled this service in Settings > Accessibility. */
        fun isEnabled(context: Context): Boolean {
            val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
            return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                it.resolveInfo.serviceInfo.packageName == context.packageName &&
                    it.resolveInfo.serviceInfo.name == VideoSwipeService::class.java.name
            }
        }

        fun openSettings(context: Context) {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private class Burst(
        val pkg: String,
        val startMs: Long,
        val startIndex: Int,
        var endIndex: Int,
        var deltaY: Int = 0,
        var deltaKnown: Boolean = false,
        var events: Int = 0,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val settledIndex = HashMap<String, Int>()   // last item index per app after a burst
    private var burst: Burst? = null
    private val finishBurst = Runnable { finish() }
    /** App whose video we paused with a tap (to tap it again afterwards), or null. */
    private var pausedPkg: String? = null

    /**
     * Phone unlocked: Android stops screen sharing whenever the phone locks, so during the study a popup
     * asks to resume (see [ResumeActivity]). Registered here because this service keeps running all the
     * time (the unlock broadcast can't be received from the manifest).
     */
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_USER_PRESENT -> {
                    Log.d(StudyResume.TAG, "unlock received")
                    // Give the system a moment to report screen sharing as stopped.
                    handler.postDelayed({ StudyResume.maybePrompt(this@VideoSwipeService) }, 700)
                    // Then a reminder every 15 min for as long as the phone stays unlocked.
                    handler.removeCallbacks(reminder)
                    handler.postDelayed(reminder, REMINDER_EVERY_MS)
                    // Permission check now and every 5 min while unlocked.
                    handler.removeCallbacks(permissionCheck)
                    handler.postDelayed({ PermissionWatch.check(this@VideoSwipeService, fromUnlock = true) }, 1_500)
                    handler.postDelayed(permissionCheck, PermissionWatch.CHECK_EVERY_MS)
                }
                // Locked / screen off: no reminders (they start again at the next unlock). The permission
                // alarm still sends one alert while locked.
                Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacks(reminder)
                    handler.removeCallbacks(permissionCheck)
                }
            }
        }
    }

    /** Every 5 min while unlocked: permission alert if one is off (see [PermissionWatch]). */
    private val permissionCheck = object : Runnable {
        override fun run() {
            PermissionWatch.check(this@VideoSwipeService)
            handler.postDelayed(this, PermissionWatch.CHECK_EVERY_MS)
        }
    }

    /** Every [REMINDER_EVERY_MS] while unlocked: notify if the session still isn't running. */
    private val reminder = object : Runnable {
        override fun run() {
            val unlocked = getSystemService(android.os.PowerManager::class.java).isInteractive &&
                !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
            if (!unlocked) return
            StudyResume.prepare(this@VideoSwipeService)
            if (StudyResume.needsResume(this@VideoSwipeService)) {
                Log.d(StudyResume.TAG, "session still off after 15 min unlocked: reminder")
                StudyResume.postReminder(this@VideoSwipeService)
            } else {
                StudyResume.cancelReminder(this@VideoSwipeService)
            }
            handler.postDelayed(this, REMINDER_EVERY_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // EXPORTED: USER_PRESENT is sent by System UI (its own app uid, not the system), so a not-exported
        // receiver never gets it. It's a protected broadcast: other apps can't send it.
        androidx.core.content.ContextCompat.registerReceiver(
            this, unlockReceiver,
            IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_OFF) },
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED
        )
        Log.d(StudyResume.TAG, "detection service connected: listening for unlock")
        // Turned back on: clears a "video detection is off" alert; keeps the backup alarm going.
        PermissionWatch.check(this)
        handler.postDelayed(permissionCheck, PermissionWatch.CHECK_EVERY_MS)
    }

    private fun onScreenPkg(): String? = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()

    /**
     * True if the feed item on screen is a livestream (TikTok / Instagram / YouTube / Facebook LIVE).
     * A live can't be paused, and tapping it does harm: in the TikTok feed a tap on a LIVE preview opens
     * the live room, and inside a live a tap sends likes to the streamer. Looks only for the "LIVE" badge
     * ("LIVE", "LIVE now", "Tap to watch LIVE", ...): exact labels, not captions that contain "live".
     * Labels in the top bar (TikTok's LIVE tab icon) are ignored, as are preloaded items off screen.
     */
    private fun isLiveOnScreen(): Boolean = runCatching {
        val root = rootInActiveWindow ?: return false
        val dm = resources.displayMetrics
        val area = Rect(0, (dm.heightPixels * 0.15f).toInt(), dm.widthPixels, dm.heightPixels)
        val r = Rect()
        root.findAccessibilityNodeInfosByText("LIVE").any { n ->
            val labels = listOfNotNull(n.text, n.contentDescription).map { it.toString().trim() }
            val isBadge = labels.any { l ->
                l == "LIVE" || l.equals("LIVE now", ignoreCase = true) ||
                    Regex("""\b(watch|join)\b.*\bLIVE\b""", RegexOption.IGNORE_CASE).containsMatchIn(l)
            }
            n.getBoundsInScreen(r)
            isBadge && n.isVisibleToUser && Rect.intersects(r, area)
        }
    }.getOrDefault(false)

    /** One short tap in the middle of the video. [done] gets true if the system performed it. */
    private fun tapVideo(done: (Boolean) -> Unit) {
        val dm = resources.displayMetrics
        val path = Path().apply { moveTo(dm.widthPixels * TAP_X, dm.heightPixels * TAP_Y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
            .build()
        var answered = false
        fun answer(ok: Boolean) {
            if (answered) return
            answered = true
            done(ok)
        }
        val sent = runCatching {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) = answer(true)
                override fun onCancelled(d: GestureDescription?) = answer(false)
            }, handler)
        }.getOrDefault(false)
        if (!sent) {
            Log.w(TAG, "tap not possible (re-enable the accessibility service to grant gestures)")
            answer(false)
        } else {
            handler.postDelayed({ answer(false) }, TAP_TIMEOUT_MS)
        }
    }

    private fun pause(pkg: String, then: (Boolean) -> Unit) {
        val onScreen = onScreenPkg()
        if (onScreen != null && onScreen != pkg) {
            Log.d(TAG, "pause: $pkg isn't on screen ($onScreen), no tap")
            then(false)
            return
        }
        if (isLiveOnScreen()) {
            // Can't pause a live, and a tap would open it / send likes: mute instead (no tap).
            Log.d(TAG, "pause: LIVE on screen in $pkg, no tap (muting instead)")
            then(false)
            return
        }
        tapVideo { ok ->
            Log.d(TAG, if (ok) "feed paused (tap) in $pkg" else "pause tap failed in $pkg")
            pausedPkg = if (ok) pkg else null
            then(ok)
        }
    }

    private fun resume() {
        val pkg = pausedPkg ?: return
        pausedPkg = null
        handler.postDelayed({
            // Only tap the same app's video: never tap into another app or the home screen.
            val onScreen = onScreenPkg()
            if (onScreen != null && onScreen != pkg && onScreen != packageName) {
                Log.d(TAG, "resume: $pkg isn't on screen anymore ($onScreen), no tap")
                return@postDelayed
            }
            if (isLiveOnScreen()) {
                // The paused video became a live (e.g. the tap opened one): a tap would send likes.
                Log.d(TAG, "resume: LIVE on screen in $pkg, no tap")
                return@postDelayed
            }
            tapVideo { ok -> Log.d(TAG, if (ok) "feed resumed (tap) in $pkg" else "resume tap failed in $pkg") }
        }, RESUME_DELAY_MS)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        val pkg = e.packageName?.toString() ?: return
        // Only TikTok, Instagram, YouTube and Facebook: swipes anywhere else are ignored (no popup).
        if (!ForegroundAppDetector.isRecordedApp(pkg)) return
        val dx = e.scrollDeltaX
        val dy = e.scrollDeltaY
        val dm = resources.displayMetrics
        val src = e.source
        val r = Rect().also { src?.getBoundsInScreen(it) }
        fun drop(reason: String) {
            Log.d(
                TAG, "drop($reason) pkg=$pkg cls=${e.className} bounds=$r screen=${dm.widthPixels}x${dm.heightPixels} " +
                    "dx=$dx dy=$dy from=${e.fromIndex} to=${e.toIndex} count=${e.itemCount}"
            )
        }

        if (!TesterController.sessionActive.value) return
        if (TesterController.popupOpen) return drop("popup open")

        // Only the full-screen feed counts (not comment lists, carousels, small widgets).
        if (src == null) return drop("no source")
        if (r.height() < dm.heightPixels * MIN_VIEW_HEIGHT || r.width() < dm.widthPixels * MIN_VIEW_WIDTH) return drop("small view")

        // Ignore horizontal scrolling (photo carousels, tab pagers). -1 means "not reported".
        val dxKnown = dx != -1 && dx != 0
        val dyKnown = dy != -1 && dy != 0
        if (dxKnown && !dyKnown) return drop("horizontal")

        val now = System.currentTimeMillis()
        ScreenCaptureService.lastScrollMs = now

        var b = burst
        if (b != null && b.pkg != pkg) {
            handler.removeCallbacks(finishBurst)
            finish()
            b = null
        }
        if (b == null) {
            val start = settledIndex[pkg] ?: e.fromIndex
            b = Burst(pkg, now, start, start)
            burst = b
        }
        if (e.fromIndex >= 0) b.endIndex = e.fromIndex
        if (dyKnown) {
            b.deltaY += dy
            b.deltaKnown = true
        }
        b.events++

        handler.removeCallbacks(finishBurst)
        handler.postDelayed(finishBurst, BURST_END_MS)
    }

    private fun finish() {
        val b = burst ?: return
        burst = null
        if (b.endIndex >= 0) settledIndex[b.pkg] = b.endIndex

        val screenH = resources.displayMetrics.heightPixels
        val (isBoundary, direction, method) = when {
            b.startIndex >= 0 && b.endIndex >= 0 ->
                Triple(b.endIndex != b.startIndex, if (b.endIndex >= b.startIndex) "next" else "previous", "index")
            b.deltaKnown ->
                Triple(abs(b.deltaY) >= screenH * MIN_SCROLL_FRACTION, if (b.deltaY >= 0) "next" else "previous", "delta")
            else -> Triple(true, "unknown", "burst")
        }
        Log.d(
            TAG, "burst pkg=${b.pkg} events=${b.events} index=${b.startIndex}->${b.endIndex} " +
                "dy=${if (b.deltaKnown) b.deltaY else "?"} -> ${if (isBoundary) "NEW VIDEO ($direction, $method)" else "same video"}"
        )
        if (isBoundary) {
            // The burst ends ~0.5 s after the scroll: the participant may have left the app by now (home
            // screen, another app, notification shade). The popup is only shown over one of the 4 apps.
            // (Unknown window = assume still the swiped app, which is a study app, so popups never get lost.)
            val onScreen = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull() ?: b.pkg
            val inStudyApp = ForegroundAppDetector.isRecordedApp(onScreen)
            if (!inStudyApp) Log.d(TAG, "swipe in ${b.pkg}, but now on screen: $onScreen -> no popup now")
            TesterController.onSwipe(b.pkg, b.startMs, direction, method, inStudyApp)
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { unregisterReceiver(unlockReceiver) }
        handler.removeCallbacks(reminder)
        handler.removeCallbacks(permissionCheck)
        // Probably turned off in Settings: check again soon (by alarm, this service is going away).
        PermissionWatch.schedule(this, 10_000)
        handler.removeCallbacks(finishBurst)
        super.onDestroy()
    }
}
