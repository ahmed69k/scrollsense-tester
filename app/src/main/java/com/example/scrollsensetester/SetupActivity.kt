package com.example.scrollsensetester

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.scrollsensetester.ui.theme.ScrollSenseTesterTheme

/**
 * "Finish the setup" popup: shown over any app when the phone is unlocked during the study and a
 * permission the study needs is off (see [PermissionWatch]), every 5 minutes until fixed. Unlike the
 * notification it also works when notifications are turned off. Lists what's off with a "Turn on"
 * button each; closes by itself once everything is on again.
 */
class SetupActivity : ComponentActivity() {

    companion object {
        private const val TAG = "PermWatch"

        fun show(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(context, SetupActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }.onFailure { Log.w(TAG, "could not show the setup popup", it) }
        }
    }

    private val missing = mutableStateOf<List<PermissionWatch.Item>>(emptyList())

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setFinishOnTouchOutside(false)
        setContent {
            ScrollSenseTesterTheme {
                SetupCard(missing.value, onFix = ::fix, onLater = { finish() })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()   // back from Settings: update the list
    }

    private fun refresh() {
        missing.value = PermissionWatch.missing(this)
        if (missing.value.isEmpty()) {
            Log.d(TAG, "setup complete again: popup closed")
            PermissionWatch.check(this)   // clears the alert
            finish()
        }
    }

    private fun fix(item: PermissionWatch.Item) {
        when (item) {
            PermissionWatch.Item.OVERLAY -> startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            PermissionWatch.Item.DETECTION -> VideoSwipeService.openSettings(this)
            PermissionWatch.Item.USAGE -> ForegroundAppDetector.openUsageAccessSettings(this)
            PermissionWatch.Item.MICROPHONE -> askOrOpenSettings(Manifest.permission.RECORD_AUDIO)
            PermissionWatch.Item.NOTIFICATIONS ->
                if (Build.VERSION.SDK_INT >= 33) askOrOpenSettings(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Asks directly; after "Don't allow" twice Android won't ask again, so open the app's settings then. */
    private fun askOrOpenSettings(permission: String) {
        val asked = getSharedPreferences("permission_watch", MODE_PRIVATE)
        val key = "asked_$permission"
        if (asked.getBoolean(key, false) && !shouldShowRequestPermissionRationale(permission)) {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        } else {
            asked.edit().putBoolean(key, true).apply()
            permissionLauncher.launch(permission)
        }
    }

    @Composable
    private fun SetupCard(
        missing: List<PermissionWatch.Item>,
        onFix: (PermissionWatch.Item) -> Unit,
        onLater: () -> Unit,
    ) {
        val warn = Color(0xFFFB7185)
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
                border = BorderStroke(1.5.dp, warn.copy(alpha = 0.5f)),
                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
            ) {
                Column(
                    Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    AppLogo(size = 52.dp)
                    Text(
                        "Finish the setup",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        "The study can't record properly because " +
                            (if (missing.size == 1) "this is" else "these are") + " turned off. " +
                            "Tap Turn on for each one.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    missing.forEach { item -> SetupItemRow(item, warn) { onFix(item) } }
                    TextButton(onClick = onLater) {
                        Text("Later", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    @Composable
    private fun SetupItemRow(item: PermissionWatch.Item, warn: Color, onFix: () -> Unit) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(warn.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    item.label,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    item.why,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(10.dp))
            Button(onClick = onFix, shape = RoundedCornerShape(12.dp)) {
                Text("Turn on", fontWeight = FontWeight.Bold)
            }
        }
    }
}
