package com.example.scrollsensetester

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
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
        handler.removeCallbacks(finishBurst)
        super.onDestroy()
    }
}
