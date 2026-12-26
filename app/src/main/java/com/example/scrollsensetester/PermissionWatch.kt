package com.example.scrollsensetester

import android.Manifest
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * During the study: a high-importance notification when a permission the study needs was turned off
 * (display over other apps, video detection, usage access, microphone).
 *  - phone unlocked: every 5 minutes, until everything is allowed again
 *  - phone locked:   once (then again every 5 min after the next unlock)
 * Two triggers: [VideoSwipeService] checks at each unlock and every 5 min on time while it runs; an
 * alarm about every minute is the backup, since turning that service off is one of the things to catch.
 * The alarm notices an unlock itself (locked at the last check, unlocked now), so the popup still comes
 * within a minute or two of unlocking without the service. Alerts stay 5 min apart either way. (Alarms
 * without the exact-alarm permission can come a bit late; while the phone is idle Android runs them
 * about every 9 min at most.) The alarm is scheduled again after a reboot or app update
 * ([PermissionWatchReceiver]).
 */
object PermissionWatch {
    private const val TAG = "PermWatch"
    private const val CHANNEL = "permission_alert"
    private const val NOTIFICATION_ID = 3
    private const val EVERY_MS = 5 * 60 * 1000L
    private const val PREFS = "permission_watch"
    /** A locked-phone alert was already sent (reset when seen unlocked, or when all is allowed). */
    private const val KEY_LOCKED_SENT = "lockedSent"
    private const val KEY_LAST_ALERT = "lastAlertMs"
    /** Phone state at the last check, to notice an unlock without the accessibility service. */
    private const val KEY_WAS_UNLOCKED = "wasUnlocked"
    /** How often the backup alarm checks (alerts are still [EVERY_MS] apart). */
    private const val ALARM_EVERY_MS = 60 * 1000L
    /** Two triggers (service loop + alarm backup) can't alert twice in a row. */
    private const val MIN_GAP_MS = EVERY_MS - 30_000L
    const val CHECK_EVERY_MS = EVERY_MS
    const val ACTION_CHECK = "com.example.scrollsensetester.action.PERMISSION_CHECK"

    /** A setup item the study needs. */
    enum class Item(val label: String, val why: String) {
        OVERLAY("Display over other apps", "Shows the questions over the videos."),
        DETECTION("Video detection", "Settings → Accessibility → ScrollSense Tester → On."),
        USAGE("Usage access", "Knows which app is open."),
        MICROPHONE("Microphone", "Records the sound of the videos."),
        NOTIFICATIONS("Notifications", "Reminds you when the study is paused."),
    }

    /** The setup items that are currently off. */
    fun missing(context: Context): List<Item> = buildList {
        if (!Settings.canDrawOverlays(context)) add(Item.OVERLAY)
        if (!VideoSwipeService.isEnabled(context)) add(Item.DETECTION)
        if (!ForegroundAppDetector.hasUsageAccess(context)) add(Item.USAGE)
        if (!granted(context, Manifest.permission.RECORD_AUDIO)) add(Item.MICROPHONE)
        if (Build.VERSION.SDK_INT >= 33 && !granted(context, Manifest.permission.POST_NOTIFICATIONS)) add(Item.NOTIFICATIONS)
    }

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** True while the app's own screen is open (its setup card is visible there: no popup on top). */
    @Volatile var appScreenVisible = false

    private fun studyRunning(context: Context): Boolean {
        AuthManager.init(context)
        StudyPeriod.load(context, AuthManager.prolificId.value)
        return AuthManager.prolificId.value != null && StudyPeriod.isRunning()
    }

    /** Starts (or keeps) the backup check; [soonMs] = when the next check runs. */
    fun schedule(context: Context, soonMs: Long = ALARM_EVERY_MS) {
        val am = context.getSystemService(AlarmManager::class.java)
        // Inexact but allowed in Doze: no exact-alarm permission needed, fires on time while the phone is in use.
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + soonMs, alarmIntent(context))
    }

    private fun alarmIntent(context: Context) = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, PermissionWatchReceiver::class.java).setAction(ACTION_CHECK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /**
     * One check: notify if needed, then schedule the next one (only while the study runs).
     * [fromUnlock] = the phone was just unlocked: the popup shows right away, even within 5 min of the last.
     */
    fun check(context: Context, fromUnlock: Boolean = false) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val unlocked = context.getSystemService(PowerManager::class.java).isInteractive &&
            !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        // Locked at the last check and unlocked now = just unlocked (also works without the service).
        val justUnlocked = fromUnlock || (unlocked && !prefs.getBoolean(KEY_WAS_UNLOCKED, true))
        prefs.edit().putBoolean(KEY_WAS_UNLOCKED, unlocked).apply()
        if (!studyRunning(context)) {
            cancel(context)
            prefs.edit().putBoolean(KEY_LOCKED_SENT, false).apply()
            return   // no next alarm: scheduled again when the study (re)starts
        }
        schedule(context)

        val off = missing(context)
        if (off.isEmpty()) {
            cancel(context)
            prefs.edit().putBoolean(KEY_LOCKED_SENT, false).apply()
            return
        }
        val now = System.currentTimeMillis()
        if (unlocked) {
            prefs.edit().putBoolean(KEY_LOCKED_SENT, false).apply()
            if (now - prefs.getLong(KEY_LAST_ALERT, 0L) < MIN_GAP_MS) {
                if (justUnlocked && !appScreenVisible) {
                    Log.d(TAG, "unlocked, off: $off -> popup")
                    SetupActivity.show(context)
                }
                return
            }
            prefs.edit().putLong(KEY_LAST_ALERT, now).apply()
            Log.d(TAG, "unlocked, off: $off -> alert + popup")
            notify(context, off)
            // The popup also works when notifications are off (the alert can't be shown then).
            if (!appScreenVisible) SetupActivity.show(context)
        } else if (!prefs.getBoolean(KEY_LOCKED_SENT, false)) {
            prefs.edit().putBoolean(KEY_LOCKED_SENT, true).putLong(KEY_LAST_ALERT, now).apply()
            Log.d(TAG, "locked, off: $off -> one alert")
            notify(context, off)
        } else {
            Log.d(TAG, "locked, off: $off (already alerted while locked)")
        }
    }

    @android.annotation.SuppressLint("MissingPermission")   // POST_NOTIFICATIONS checked via Item.NOTIFICATIONS
    private fun notify(context: Context, off: List<Item>) {
        if (Item.NOTIFICATIONS in off) {
            Log.w(TAG, "can't alert: notifications not allowed (popup only)")
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Permission alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Tells you when a permission the study needs was turned off."
            }
        )
        val open = PendingIntent.getActivity(
            context, 2,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val list = off.joinToString(", ") { it.label }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_eye)
            .setContentTitle("Permission needed for the study")
            .setContentText("Turned off: $list. Tap to fix.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "The study can't record properly because this is turned off: $list.\nTap to open the app and turn it back on."
            ))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n) }
            .onFailure { Log.w(TAG, "alert not posted", it) }
    }

    fun cancel(context: Context) = NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
}

/** The 5-minute alarm, plus re-scheduling after a reboot or app update. */
class PermissionWatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            PermissionWatch.ACTION_CHECK -> PermissionWatch.check(context)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> PermissionWatch.schedule(context, 30_000)
        }
    }
}
