package com.example.scrollsensetester

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Participants enter their Prolific ID and accept the notice; no account or password. */
@Composable
fun LoginScreen() {
    var prolificId by rememberSaveable { mutableStateOf("") }
    var acceptedTerms by rememberSaveable { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showNotice by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (showNotice) PrivacyNoticeDialog(onDismiss = { showNotice = false })

    fun submit() {
        errorMessage = AuthManager.validateProlificId(prolificId)
            ?: if (!acceptedTerms) "Please accept the Terms & Privacy Notice to take part." else null
        if (errorMessage != null) return
        isLoading = true
        scope.launch {
            try {
                AuthManager.enter(prolificId)
            } catch (e: Exception) {
                errorMessage = AuthManager.friendlyError(e)
            } finally {
                isLoading = false
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            AppLogo(size = 72.dp)
            Spacer(Modifier.height(16.dp))
            Text("ScrollSense Tester", style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold))
            Text(
                "Enter your Prolific ID to take part",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(32.dp))

            OutlinedTextField(
                value = prolificId,
                onValueChange = { prolificId = it.replace(" ", ""); errorMessage = null },
                label = { Text("Prolific ID") },
                supportingText = { Text("24 letters and numbers, shown in your Prolific account") },
                singleLine = true,
                enabled = !isLoading,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
                Checkbox(
                    checked = acceptedTerms,
                    onCheckedChange = { acceptedTerms = it; errorMessage = null },
                    enabled = !isLoading
                )
                ConsentCheckboxText(onOpenNotice = { showNotice = true }, modifier = Modifier.padding(top = 12.dp))
            }

            errorMessage?.let {
                Spacer(Modifier.height(12.dp))
                Text(
                    it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(24.dp))
            Button(
                onClick = { submit() },
                enabled = !isLoading && acceptedTerms && prolificId.isNotBlank(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary
                    )
                } else {
                    Text("Continue", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
