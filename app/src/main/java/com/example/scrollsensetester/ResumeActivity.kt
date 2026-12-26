package com.example.scrollsensetester

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.scrollsensetester.ui.theme.ScrollSenseTesterTheme

/**
 * Popup shown when the phone is unlocked during the study: Android stops screen sharing whenever the
 * phone locks, and a new "Start" tap is needed every time. The card explains this; "Continue" opens
 * Android's screen-sharing dialog and, once allowed, recording resumes straight away (no need to open
 * the app). Launched by [VideoSwipeService] on unlock, see [StudyResume.maybePrompt].
 */
class ResumeActivity : ComponentActivity() {

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            StudyResume.resume(this, res.resultCode, data)
            Log.d(StudyResume.TAG, "screen sharing allowed: recording resumed")
        } else {
            Log.d(StudyResume.TAG, "screen sharing not allowed: asks again at the next unlock")
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StudyResume.prepare(this)
        // Nothing to resume (e.g. resumed in the app meanwhile, study over): close.
        if (!StudyResume.needsResume(this)) {
            finish()
            return
        }
        setFinishOnTouchOutside(false)
        setContent {
            ScrollSenseTesterTheme {
                ResumeCard(onContinue = { askForScreenSharing() })
            }
        }
    }

    private fun askForScreenSharing() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Whole display only (single-app capture would miss the feed app), as in MainActivity.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    @Composable
    private fun ResumeCard(onContinue: () -> Unit) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xB3000000)),
            contentAlignment = Alignment.Center
        ) {
            Card(
                modifier = Modifier
                    .padding(24.dp)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(26.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
            ) {
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    AppLogo(size = 52.dp)
                    Text(
                        "Continue the study",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        "Your phone stops screen sharing every time it locks. " +
                            "Tap Continue, then tap \"Start\" on the next screen to carry on.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = onContinue,
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Continue", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

/** Decides when the unlock popup is needed, and resumes recording from it. */
object StudyResume {
    const val TAG = "Resume"

    /** Loads what the popup needs (the app process may have been restarted by the system). */
    fun prepare(context: Context) {
        AuthManager.init(context)
        CloudSync.init(context)
        StudyPeriod.load(context, AuthManager.prolificId.value)
        if (AuthManager.user.value != null) CloudSync.refreshConsent()
        ScreenCaptureService.onShutdown = { TesterController.onCaptureStopped() }
    }

    /** Signed in, study started and not over, overlay allowed, but screen sharing is off. */
    fun needsResume(context: Context): Boolean =
        AuthManager.user.value != null &&
            AuthManager.prolificId.value != null &&
            StudyPeriod.isRunning() &&
            !ScreenCaptureService.projectionAlive &&
            Settings.canDrawOverlays(context)

    /** Called on unlock by [VideoSwipeService]: shows the popup if recording has to be resumed. */
    fun maybePrompt(context: Context) {
        prepare(context)
        if (!needsResume(context)) {
            Log.d(
                TAG, "no popup: signedIn=${AuthManager.user.value != null} " +
                    "id=${AuthManager.prolificId.value != null} studyRunning=${StudyPeriod.isRunning()} " +
                    "sharingOn=${ScreenCaptureService.projectionAlive} overlay=${Settings.canDrawOverlays(context)}"
            )
            return
        }
        if (PermissionWatch.missing(context).any { it != PermissionWatch.Item.NOTIFICATIONS }) {
            // Recording can't work yet: the "Finish the setup" popup comes first (shown by PermissionWatch).
            Log.d(TAG, "no resume popup: setup incomplete")
            return
        }
        Log.d(TAG, "phone unlocked, screen sharing is off: asking to resume")
        runCatching {
            context.startActivity(
                Intent(context, ResumeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }.onFailure { Log.w(TAG, "could not show the resume popup", it) }
    }

    private const val REMINDER_CHANNEL = "study_reminder"
    private const val REMINDER_ID = 2

    /**
     * "Recording is paused" reminder (repeated every 15 min by [VideoSwipeService] while the phone is
     * unlocked and the session is off). Tapping it opens the resume popup. Each post alerts again.
     */
    fun postReminder(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(REMINDER_CHANNEL, "Study reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Reminds you to continue the study when recording is paused."
            }
        )
        val open = PendingIntent.getActivity(
            context, 1,
            Intent(context, ResumeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(context, REMINDER_CHANNEL)
            .setSmallIcon(R.drawable.ic_eye)
            .setContentTitle("The study is paused")
            .setContentText("Tap to continue the study: recording stopped when your phone locked.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "Tap to continue the study. Your phone stopped screen sharing when it locked, so nothing is being recorded right now."
            ))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .build()
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "reminder not posted: notifications not allowed")
            return
        }
        runCatching { NotificationManagerCompat.from(context).notify(REMINDER_ID, n) }
            .onFailure { Log.w(TAG, "reminder not posted", it) }
    }

    fun cancelReminder(context: Context) {
        NotificationManagerCompat.from(context).cancel(REMINDER_ID)
    }

    /** Screen sharing was allowed: start capturing and resume the session (same as Resume in the app). */
    fun resume(context: Context, resultCode: Int, data: Intent) {
        cancelReminder(context)
        ContextCompat.startForegroundService(
            context,
            Intent(context, ScreenCaptureService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
        )
        if (StudyPeriod.isOver()) return
        StudyPeriod.begin()
        TesterController.startSession(context, MainActivity.SERVER_URL, MainActivity.API_KEY)
    }
}
