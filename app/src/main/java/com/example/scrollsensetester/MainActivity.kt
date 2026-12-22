package com.example.scrollsensetester

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.scrollsensetester.ui.theme.ScrollSenseTesterTheme

class MainActivity : ComponentActivity() {

    companion object {
        // Same classifier server as ScrollSense (util/server/server.py on Cloud Run).
        private const val SERVER_URL = "https://screencat-server-425814228803.europe-west1.run.app"
        private const val API_KEY = "pick-a-secret"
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
            TesterController.startSession(this, SERVER_URL, API_KEY)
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
        AuthManager.init()
        CloudSync.init()
        ScreenCaptureService.onShutdown = { TesterController.onCaptureStopped() }
        warmUpServer()

        setContent {
            ScrollSenseTesterTheme {
                val user by AuthManager.user.collectAsState()
                LaunchedEffect(user?.uid) {
                    if (user == null) CloudSync.resetConsentState()
                    if (user != null) {
                        CloudSync.recordPendingConsent()
                        CloudSync.refreshConsent()
                    }
                }
                if (user == null) {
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
    }

    private fun signOut() {
        TesterController.stopSession()
        if (ScreenCaptureService.projectionAlive) ScreenCaptureService.shutdown(this)
        AuthManager.logout()
    }

    private fun onStartClicked() {
        warmUpServer()
        if (ScreenCaptureService.projectionAlive) {
            TesterController.startSession(this, SERVER_URL, API_KEY)
            return
        }
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())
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
        val stats by TesterController.stats.collectAsState()
        val username by AuthManager.username.collectAsState()
        val ready = hasOverlay.value && hasSwipeService.value && hasUsageAccess.value && consentOk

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
                            username?.let { "@$it" } ?: "Rate the videos you watch",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { signOut() }) { Text("Sign out") }
                }

                SessionControlCard(active = active, ready = ready)

                if (!active) {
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
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FeatureHeader(
                            "📊", if (active) "Session running" else "This app session",
                            MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(2.dp))
                        StatRow("Videos rated", stats.rated)
                        StatRow("Skipped by you", stats.skipped)
                        StatRow("Recorded without asking", stats.notAsked)
                        StatRow("Too short (no popup)", stats.tooShort)
                        StatRow("False swipe detections", stats.falseSwipes)
                        StatRow("Uploaded", stats.uploaded)
                        StatRow("Waiting for results", stats.waiting)
                        if (stats.lastSwipe.isNotBlank()) {
                            Text(
                                "Last swipe: ${stats.lastSwipe}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Text(
                    "How it works: start a session, open TikTok, Reels or Shorts and scroll as usual. Every " +
                        "${TesterController.PROMPT_EVERY} videos, when you swipe on, a popup asks how you feel at " +
                        "the moment (two 1–9 scales), then what kind of video the last one was. Pick every category that fits " +
                        "(the best fit first). If the popup appears although you didn't change video, tap " +
                        "\"I didn't change video\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    /** Status pill + start/stop button, styled like ScrollSense's ActiveControlCard. */
    @Composable
    private fun SessionControlCard(active: Boolean, ready: Boolean) {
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
                            active -> "SESSION ACTIVE"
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

                Spacer(Modifier.height(14.dp))
                Text(
                    if (active) "Scroll your feed: a popup asks about each video."
                    else "Start, then open TikTok, Reels or Shorts.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(22.dp))

                Button(
                    onClick = { if (active) TesterController.stopSession() else onStartClicked() },
                    enabled = active || ready,
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) MaterialTheme.colorScheme.error else primary
                    ),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 4.dp),
                    modifier = Modifier.fillMaxWidth().height(58.dp)
                ) {
                    Text(
                        if (active) "■  Stop session" else "▶  Start session",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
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

    @Composable
    private fun StatRow(label: String, value: Int) {
        Row {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                value.toString(),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}
