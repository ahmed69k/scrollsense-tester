package com.example.scrollsensetester

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

/**
 * Terms & Privacy Notice of the TESTER study (separate from ScrollSense's; accepted separately and
 * stored under tester_users/{uid}/consent). Bump [VERSION] when the text changes materially and
 * update the same string in database.rules.json.
 */
object PrivacyNotice {
    const val VERSION = "tester-2026-12-25-v3" // keep in sync with database.rules.json
    const val LAST_UPDATED = "25 December 2026"

    private const val CONTROLLER = "Ahmed Assem"
    private const val CONTACT = "ahmedassem04@gmail.com"

    const val CONSENT_SUMMARY_PREFIX = "I accept the "
    const val CONSENT_LINK_TEXT = "Terms & Privacy Notice"
    const val CONSENT_SUMMARY_SUFFIX =
        " and agree to take part in the ScrollSense Tester study: for every video I watch during a " +
        "session, screenshots, the on-screen text, a transcript of the audio, the classification results " +
        "and my own answers (including how I feel at that moment) are stored together with my Prolific ID and reviewed " +
        "by the researchers."

    val sections: List<Pair<String, String>> = listOf(
        "About this study" to
            "ScrollSense Tester checks how well the ScrollSense content classifier works. The study runs for " +
            "5 days from when you start it. While it runs, the app analyses the videos you watch in TikTok, Instagram, YouTube and Facebook, and nothing " +
            "else. Once every " +
            "${TesterController.PROMPT_EVERY} videos, when you swipe on, it asks you how you feel at that " +
            "moment (two 1–9 scales: how pleasant and how calm or excited) and which categories the video " +
            "belonged to. Your answers are compared with the " +
            "classifier's results to measure and improve its accuracy and to understand how content affects " +
            "viewers. Participation is voluntary.\n" +
            "Researcher / data controller: $CONTROLLER. Contact: $CONTACT.",

        "What is recorded" to
            "For every video you watch during a session:\n" +
            "• for the videos you are asked about: how you felt at that moment (your two 1–9 ratings), " +
            "the categories you chose, an optional note and how long you took to answer;\n" +
            "• the app it was watched in, how long you watched it and its position in the session;\n" +
            "• for every 5 seconds of the video: a small, low-quality screenshot (480 pixels on the longest " +
            "side), the text read from the screen (on your phone), a transcript of the speech in the audio " +
            "and its language, and the classification results.\n" +
            "Only TikTok, Instagram, YouTube and Facebook are recorded: whatever you do in any other app or " +
            "on the home screen is discarded on your phone and never stored or sent. No date or clock time " +
            "is stored, and the raw audio is not stored. Nothing is recorded when no session is running.",

        "Video detection" to
            "To notice when you swipe to the next video, the app uses an accessibility service that only " +
            "looks at scroll movements in TikTok, Instagram, YouTube and Facebook (and the size of the " +
            "scrolling area). It does not read " +
            "what you type and does nothing while no session is running. You can turn it off at any time in " +
            "Settings → Accessibility.",

        "How recordings are linked to you" to
            "Every video is stored under your Prolific ID, so the researchers can link your recordings to " +
            "your Prolific participation (for example to pay you). The researchers do not get your name from " +
            "this app, but Prolific knows who you are, so the data is pseudonymous, not anonymous. A " +
            "screenshot can also reveal who you are if your name, face or contacts are visible on screen.",

        "Please be careful what you show" to
            "Recording runs during the whole study. While screen sharing is on, avoid opening anything you " +
            "or others would not want the researchers to see, such as private messages, banking, health " +
            "information or intimate content.",

        "Sensitive information" to
            "The recorded content and your answers may reveal sensitive information (for example about " +
            "your mental health or mood, sexuality, health, religious or political views). It is processed only with your explicit " +
            "consent and only for this research.",

        "Who can see it, where and how long" to
            "Only the research team can access the recordings. They are stored in Google Firebase Realtime " +
            "Database in Belgium (EU); the analysis server (Google Cloud Run) is also in Belgium and does not " +
            "store anything. Firebase Authentication may process data outside the EU under Google's Data " +
            "Processing Terms and the EU Standard Contractual Clauses. Data is kept for the duration of the " +
            "research project and then deleted or fully anonymised. Results are only published in aggregated " +
            "or anonymised form; screenshots, transcripts and on-screen text are never published.",

        "Legal basis and your rights" to
            "Your explicit consent (GDPR Art. 6(1)(a) and 9(2)(a)), for scientific research with the safeguards " +
            "of Art. 89. You can withdraw at any time without giving a reason: contact $CONTACT (or message " +
            "the researchers on Prolific) with your Prolific ID and we will delete your recordings. You can also " +
            "access, correct or export your data, restrict or object to its processing, and complain to your " +
            "national data protection authority.",

        "Terms of use" to
            "ScrollSense Tester is a research prototype provided \"as is\". Use it only on your own device and " +
            "do not use it to record other people without their knowledge.",

        "Changes to this notice" to
            "If this notice changes in a way that affects you, the app will ask you to accept it again."
    )
}

@Composable
fun ConsentCheckboxText(onOpenNotice: () -> Unit, modifier: Modifier = Modifier) {
    val linkStyle = TextLinkStyles(
        SpanStyle(
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            textDecoration = TextDecoration.Underline
        )
    )
    Text(
        text = buildAnnotatedString {
            append(PrivacyNotice.CONSENT_SUMMARY_PREFIX)
            withLink(LinkAnnotation.Clickable("terms", linkStyle) { onOpenNotice() }) {
                append(PrivacyNotice.CONSENT_LINK_TEXT)
            }
            append(PrivacyNotice.CONSENT_SUMMARY_SUFFIX)
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
    )
}

/** Blocking dialog until the signed-in account accepted the current tester notice. */
@Composable
fun ConsentUpdateDialog(onSignOut: () -> Unit) {
    var accepted by remember { mutableStateOf(false) }
    var showNotice by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    if (showNotice) PrivacyNoticeDialog(onDismiss = { showNotice = false })

    AlertDialog(
        onDismissRequest = { },
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text("Join the tester study", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "During sessions, screenshots, on-screen text, an audio transcript and the classification " +
                        "results of every video you watch are stored with your Prolific ID. Once every ${TesterController.PROMPT_EVERY} videos you are asked how " +
                        "you feel at that moment and what kind of video the last one was; your answers are stored too. Please read the notice and accept to continue.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Row(verticalAlignment = Alignment.Top) {
                    Checkbox(checked = accepted, onCheckedChange = { accepted = it; error = null }, enabled = !busy)
                    ConsentCheckboxText(onOpenNotice = { showNotice = true }, modifier = Modifier.padding(top = 12.dp))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = accepted && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            CloudSync.acceptCurrentConsent()
                        } catch (e: Exception) {
                            error = "Couldn't save your answer. Check your connection and try again."
                        } finally {
                            busy = false
                        }
                    }
                }
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text("Accept", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onSignOut) { Text("Sign out") } }
    )
}

@Composable
fun PrivacyNoticeDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Terms & Privacy Notice", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                        Text(
                            "Last updated ${PrivacyNotice.LAST_UPDATED}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                HorizontalDivider()
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    PrivacyNotice.sections.forEach { (title, body) ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.primary)
                            Text(body, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}
