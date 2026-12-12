package com.example.scrollsensetester

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Process
import android.provider.Settings
import kotlin.math.abs

/**
 * Copied from ScrollSense (RCCOSM). Finds the part of the screen that is actual content (the playing
 * video) by looking at which pixels change across the frames of one window; app UI is static.
 * Returns null when nothing clearly moves - callers then fall back to the screen minus the bars.
 */
object ContentRegion {

    private const val GW = 54
    private const val GH = 96
    private const val PIXEL_DIFF = 22
    private const val LINE_FRAC = 0.2f
    private const val MIN_AREA = 0.12f

    private const val APP_HEADER_DP = 56f
    private const val APP_TAB_BAR_DP = 64f

    @Volatile var topBar = 0.10f
        private set
    @Volatile var bottomBar = 0.12f
        private set

    @android.annotation.SuppressLint("DiscouragedApi", "InternalInsetResource")
    fun configure(context: Context) {
        val res = context.resources
        val dm = res.displayMetrics
        val h = dm.heightPixels.toFloat().takeIf { it > 0 } ?: return
        fun dimen(name: String, fallbackDp: Float): Float {
            val id = res.getIdentifier(name, "dimen", "android")
            return if (id > 0) res.getDimensionPixelSize(id).toFloat() else fallbackDp * dm.density
        }
        val status = dimen("status_bar_height", 24f)
        val nav = dimen("navigation_bar_height", 48f)
        topBar = ((status + APP_HEADER_DP * dm.density) / h).coerceIn(0.05f, 0.20f)
        bottomBar = ((nav + APP_TAB_BAR_DP * dm.density) / h).coerceIn(0.07f, 0.22f)
    }

    fun barsCropped(w: Int, h: Int): Rect =
        Rect(0, (h * topBar).toInt(), w, (h * (1 - bottomBar)).toInt())

    private val UI_LABELS = setOf(
        "home", "friends", "inbox", "profile", "following", "for you", "foryou", "explore", "live",
        "shorts", "subscriptions", "you", "library", "search", "reels", "discover", "shop", "create",
        "notifications", "messages", "activity", "stem", "me", "feed", "for you following",
        "following for you", "nearby", "subscribe", "subscribed", "share", "remix", "comments"
    )

    fun isUiLabel(line: String): Boolean {
        val norm = line.lowercase().replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim()
        if (norm.isEmpty()) return false
        if (norm in UI_LABELS) return true
        val words = norm.split(' ')
        return words.size in 2..6 && words.all { it in UI_LABELS || it == "for" }
    }

    fun detect(frames: List<Bitmap>): Rect? {
        val usable = frames.filter { !it.isRecycled }
        if (usable.size < 2) return null
        val w = usable.last().width
        val h = usable.last().height

        val moved = BooleanArray(GW * GH)
        var prev: IntArray? = null
        for (f in usable) {
            val lum = luminanceGrid(f)
            prev?.let { p -> for (i in lum.indices) if (abs(lum[i] - p[i]) > PIXEL_DIFF) moved[i] = true }
            prev = lum
        }

        val rowMin = (GH * topBar).toInt() + 1
        val rowMax = (GH * (1 - bottomBar)).toInt() - 1
        val rows = (rowMin..rowMax).filter { y ->
            (0 until GW).count { x -> moved[y * GW + x] } >= GW * LINE_FRAC
        }
        if (rows.isEmpty()) return null
        val cols = (0 until GW).filter { x ->
            rows.count { y -> moved[y * GW + x] } >= rows.size * LINE_FRAC
        }
        if (cols.isEmpty()) return null

        val top = (rows.first() - 1).coerceAtLeast(rowMin)
        val bottom = (rows.last() + 1).coerceAtMost(rowMax)
        val left = (cols.first() - 1).coerceAtLeast(0)
        val right = (cols.last() + 1).coerceAtMost(GW - 1)
        val area = (bottom - top + 1).toFloat() * (right - left + 1) / (GW * GH)
        if (area < MIN_AREA) return null

        return Rect(
            left * w / GW, top * h / GH,
            ((right + 1) * w / GW).coerceAtMost(w), ((bottom + 1) * h / GH).coerceAtMost(h)
        )
    }

    private fun luminanceGrid(src: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(src, GW, GH, true)
        val px = IntArray(GW * GH)
        small.getPixels(px, 0, GW, 0, 0, GW, GH)
        if (small !== src) small.recycle()
        return IntArray(px.size) { i ->
            val c = px[i]
            (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        }
    }
}

/**
 * Which app is in the foreground, from usage events (needs Usage Access). Used to skip the home
 * screen, launcher, system UI, settings and this app itself.
 */
class ForegroundAppDetector(private val context: Context) {

    private val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
    private var lastPackage: String? = null
    private var lastQueryMs = 0L

    val excluded: Set<String> by lazy { excludedPackages(context) }

    fun current(): String? {
        val m = usm ?: return null
        val now = System.currentTimeMillis()
        val from = if (lastQueryMs == 0L) now - 60 * 60_000L else lastQueryMs - 2_000L
        lastQueryMs = now
        try {
            val events = m.queryEvents(from, now)
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) lastPackage = e.packageName
            }
        } catch (_: Exception) {
            // usage access not granted -> unknown
        }
        return lastPackage
    }

    fun isContentApp(pkg: String?): Boolean = pkg == null || pkg !in excluded

    companion object {
        /** Packages that are never content: launchers, system UI, settings, this app. */
        fun excludedPackages(context: Context): Set<String> {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val launchers = context.packageManager
                .queryIntentActivities(home, PackageManager.MATCH_ALL)
                .map { it.activityInfo.packageName }
            return launchers.toSet() + setOf(
                context.packageName,
                "android",
                "com.android.systemui",
                "com.android.settings",
                "com.android.permissioncontroller",
                "com.google.android.permissioncontroller",
                "com.google.android.apps.nexuslauncher",
            )
        }

        fun hasUsageAccess(context: Context): Boolean {
            val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
            return mode == AppOpsManager.MODE_ALLOWED
        }

        fun openUsageAccessSettings(context: Context) {
            context.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }

        /** "TikTok" for com.zhiliaoapp.musically; falls back to the package name. */
        fun appName(context: Context, pkg: String?): String {
            if (pkg.isNullOrBlank()) return ""
            return runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
        }
    }
}
