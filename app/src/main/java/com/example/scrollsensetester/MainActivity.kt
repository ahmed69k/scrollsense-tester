package com.example.scrollsensetester

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.scrollsensetester.ui.theme.ScrollSenseTesterTheme
import kotlinx.coroutines.delay
import java.util.Locale

class MainActivity : ComponentActivity() {

    companion object {
        // Same classifier server as ScrollSense (util/server/server.py on Cloud Run).
        // Also used by ResumeActivity (resuming from the unlock popup).
        const val SERVER_URL = "https://screencat-server-425814228803.europe-west1.run.app"
        const val API_KEY = "pick-a-secret"
    }

    /** Permission state, refreshed in onResume (the user grants most of them in system Settings). */
    private val hasOverlay = mutableStateOf(false)
    private val hasSwipeService = mutableStateOf(false)
    private val hasUsageAccess = mutableStateOf(false)

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, ScreenCaptureService::class.java)
                    .putExtra("code", res.resultCode)
                    .putExtra("data", data)
            )
            startRecording()
        } else {
            Toast.makeText(this, "Screen capture permission is required", Toast.LENGTH_SHORT).show()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Android 14+: whole display only (single-app capture would miss the feed app).
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(captureIntent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AuthManager.init(this)
        CloudSync.init(this)
        ScreenCaptureService.onShutdown = { TesterController.onCaptureStopped() }
        warmUpServer()

        setContent {
            ScrollSenseTesterTheme {
                val user by AuthManager.user.collectAsState()
                val prolificId by AuthManager.prolificId.collectAsState()
                LaunchedEffect(prolificId) {
                    StudyPeriod.load(this@MainActivity, prolificId)
                }
                LaunchedEffect(user?.uid) {
                    if (user == null) CloudSync.resetConsentState()
                    if (user != null) {
                        CloudSync.recordPendingConsent()
                        CloudSync.refreshConsent()
                    }
                }
                if (user == null || prolificId == null) {
                    LoginScreen()
                } else {
                    val consentLoaded by CloudSync.consentLoaded.collectAsState()
                    val consentVersion by CloudSync.consentVersion.collectAsState()
                    if (consentLoaded && consentVersion != PrivacyNotice.VERSION) {
                        ConsentUpdateDialog(onSignOut = { signOut() })
                    }
                    MainScreen(consentOk = consentVersion == PrivacyNotice.VERSION)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hasOverlay.value = Settings.canDrawOverlays(this)
        hasSwipeService.value = VideoSwipeService.isEnabled(this)
        hasUsageAccess.value = ForegroundAppDetector.hasUsageAccess(this)
        // Fixed in Settings? Clears the permission alert (and keeps the 5-min check running in the study).
        PermissionWatch.appScreenVisible = true
        PermissionWatch.check(this)
    }

    override fun onPause() {
        PermissionWatch.appScreenVisible = false
        super.onPause()
    }

    private fun signOut() {
        TesterController.stopSession()
        if (ScreenCaptureService.projectionAlive) ScreenCaptureService.shutdown(this)
        AuthManager.logout()
    }

    private fun onStartClicked() {
        warmUpServer()
        if (ScreenCaptureService.projectionAlive) {
            startRecording()
            return
        }
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())
    }

    /** Starts the 5-day study on the first start (later calls resume it) and records. */
    private fun startRecording() {
        if (StudyPeriod.isOver()) return
        StudyPeriod.begin()
        StudyResume.cancelReminder(this)
        TesterController.startSession(this, SERVER_URL, API_KEY)
        PermissionWatch.check(this)   // starts the 5-min permission check for the study
    }

    /** Hidden dev stop (5 taps on the countdown): ends recording and forgets the study, no feedback. */
    private fun devStop() {
        TesterController.stopSession()
        StudyPeriod.reset()
    }

    /** GET /health so a scaled-to-zero Cloud Run instance starts loading models now. */
    private fun warmUpServer() {
        Thread {
            runCatching {
                val conn = java.net.URL("$SERVER_URL/health").openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 60_000
                try { Log.d("ScreenCat", "server warm-up: HTTP ${conn.responseCode}") } finally { conn.disconnect() }
            }.onFailure { Log.w("ScreenCat", "server warm-up failed: ${it.message}") }
        }.start()
    }

    @Composable
    private fun MainScreen(consentOk: Boolean) {
        val active by TesterController.sessionActive.collectAsState()
        val prolificId by AuthManager.prolificId.collectAsState()
        val studyStart by StudyPeriod.startMs.collectAsState()
        val ready = hasOverlay.value && hasSwipeService.value && hasUsageAccess.value && consentOk

        // Clock for the countdown; also ends the session when the 5 days are over.
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(studyStart) {
            while (true) {
                now = System.currentTimeMillis()
                if (StudyPeriod.isOver(now) && TesterController.sessionActive.value) TesterController.stopSession()
                delay(1_000)
            }
        }
        val study = when {
            studyStart == 0L -> Study.NOT_STARTED
            now < StudyPeriod.endMs(studyStart) -> Study.RUNNING
            else -> Study.OVER
        }
        val remainingMs = if (studyStart == 0L) StudyPeriod.DURATION_MS
            else (StudyPeriod.endMs(studyStart) - now).coerceAtLeast(0)

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Branding header with the eye logo (same layout as ScrollSense)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppLogo(size = 42.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "ScrollSense Tester",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
                        )
                        Text(
                            prolificId?.let { "Prolific ID: $it" } ?: "Rate the videos you watch",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    // No signing out mid-study (it would stop recording).
                    if (study != Study.RUNNING) TextButton(onClick = { signOut() }) { Text("Sign out") }
                }

                SessionControlCard(active = active, ready = ready, study = study, remainingMs = remainingMs)

                if (!active && study != Study.OVER) {
                    BrandCard {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            FeatureHeader(
                                "🔐", "Setup", MaterialTheme.colorScheme.primary,
                                subtitle = if (ready) "All set" else "Allow the items below to start"
                            )
                            SetupRow(
                                "Display over other apps", "Shows the rating popup over the feed.", hasOverlay.value
                            ) {
                                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                            }
                            SetupRow(
                                "Video detection", "Settings → Accessibility → ScrollSense Tester → On.", hasSwipeService.value
                            ) { VideoSwipeService.openSettings(this@MainActivity) }
                            SetupRow(
                                "Usage access", "Knows which app is open (skips the home screen).", hasUsageAccess.value
                            ) { ForegroundAppDetector.openUsageAccessSettings(this@MainActivity) }
                        }
                    }
                }

                BrandCard {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        FeatureHeader("📋", "How it works", MaterialTheme.colorScheme.primary)
                        listOf(
                            "Start the study once. It runs for 5 days.",
                            "Use TikTok, Instagram, YouTube or Facebook as you normally would.",
                            "If screen sharing stops (for example when the phone locks), open this app and tap Resume.",
                            "Now and then, a popup asks how you feel and what the last video was about.",
                            "Pick every category that fits, the best fit first.",
                            "If a popup appears but you didn't change video, tap \"I didn't change video\".",
                        ).forEach { Bullet(it) }
                    }
                }
            }
        }
    }

    private enum class Study { NOT_STARTED, RUNNING, OVER }

    /**
     * Status pill + start button / 5-day countdown, styled like ScrollSense's ActiveControlCard. There is
     * no stop button: 5 quick taps on the countdown stop the study, without any feedback (dev only).
     */
    @Composable
    private fun SessionControlCard(active: Boolean, ready: Boolean, study: Study, remainingMs: Long) {
        val primary = MaterialTheme.colorScheme.primary
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(26.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(
                1.5.dp,
                if (active) primary.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
        ) {
            Column(
                Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (active) primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 16.dp, vertical = 7.dp)
                ) {
                    PulsingDot(
                        color = if (active) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        active = active
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = when {
                            study == Study.OVER -> "STUDY COMPLETE"
                            active -> "SESSION ACTIVE"
                            study == Study.RUNNING -> "PAUSED"
                            ready -> "READY TO START"
                            else -> "SETUP NEEDED"
                        },
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = if (active) primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                }

                if (study != Study.NOT_STARTED) {
                    Spacer(Modifier.height(18.dp))
                    Countdown(remainingMs, highlight = active)
                }

                Spacer(Modifier.height(14.dp))
                Text(
                    when {
                        study == Study.OVER -> "Thank you for taking part!"
                        active -> "Scroll your feed as usual. Recording continues in the background."
                        study == Study.RUNNING -> "Screen sharing stopped (for example when the phone locked). " +
                            "Tap Resume to continue the study."
                        else -> "The study runs for 5 days from when you start."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )

                // Start (first time) or Resume (sharing stopped). Never a stop button.
                if (!active && study != Study.OVER) {
                    Spacer(Modifier.height(22.dp))
                    Button(
                        onClick = { onStartClicked() },
                        enabled = ready,
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = primary),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 4.dp),
                        modifier = Modifier.fillMaxWidth().height(58.dp)
                    ) {
                        Text(
                            if (study == Study.RUNNING) "▶  Resume" else "▶  Start the study",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                }
            }
        }
    }

    /** Surface card with the thin brand-tinted border used throughout ScrollSense. */
    @Composable
    private fun BrandCard(content: @Composable ColumnScope.() -> Unit) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            content = content
        )
    }

    /** One line of the "How it works" list: a small brand-coloured dot, then the text. */
    @Composable
    private fun Bullet(text: String) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                Modifier
                    .padding(top = 7.dp)
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    @Composable
    private fun SetupRow(title: String, hint: String, done: Boolean, onFix: () -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (done) "✅" else "⚠️", modifier = Modifier.padding(end = 10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!done) {
                Button(onClick = onFix, shape = RoundedCornerShape(14.dp)) {
                    Text("Allow", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold))
                }
            }
        }
    }

    /** "4d 23:59:59" until the study ends. Tapping it 5 times quickly stops the study (no ripple, no message). */
    @Composable
    private fun Countdown(remainingMs: Long, highlight: Boolean) {
        var taps by remember { mutableIntStateOf(0) }
        var lastTap by remember { mutableLongStateOf(0L) }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.pointerInput(Unit) {
                detectTapGestures {
                    val t = SystemClock.elapsedRealtime()
                    taps = if (t - lastTap < 1_500) taps + 1 else 1
                    lastTap = t
                    if (taps >= 5) {
                        taps = 0
                        devStop()
                    }
                }
            }
        ) {
            Text(
                formatRemaining(remainingMs),
                style = MaterialTheme.typography.displaySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                )
            )
            Text(
                "until the study ends",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    private fun formatRemaining(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%dd %02d:%02d:%02d", s / 86_400, s % 86_400 / 3600, s % 3600 / 60, s % 60)
    }
}
