package com.marvis.ai.ui.orb

import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marvis.ai.ai.ApiStatus
import com.marvis.ai.ai.SettingsStore
import com.marvis.ai.core.network.ProviderId
import com.marvis.ai.core.network.Providers

/**
 * Brain AI provider: 1-tap presets (OpenRouter, Google AI Studio / Gemini, Groq) or a custom OpenAI-compatible endpoint.
 * Each provider keeps its own key, stored with the Android Keystore (EncryptedSharedPreferences). Used in the hold-orb
 * panel and in the full settings screen.
 */
@Composable
fun BrainProviderPanel(
    settings: SettingsStore, apiStatus: ApiStatus, apiDetail: String,
    onTest: () -> Unit, onSwitched: () -> Unit, firstRun: Boolean = false,
) {
    val ctx = LocalContext.current
    val provider by settings.provider.collectAsStateWithLifecycle()
    val activeKey by settings.apiKey.collectAsStateWithLifecycle()
    val customBase by settings.customBaseUrl.collectAsStateWithLifecycle()
    val customModel by settings.customModel.collectAsStateWithLifecycle()
    var keyInput by remember(provider) { mutableStateOf("") }
    var base by remember(customBase) { mutableStateOf(customBase) }
    var model by remember(customModel) { mutableStateOf(customModel) }
    var show by remember { mutableStateOf(false) }

    val (statusText, statusColor) = when (apiStatus) {
        ApiStatus.CONNECTED -> "Connected" to MaterialTheme.colorScheme.primary
        ApiStatus.CHECKING -> "Checking…" to MaterialTheme.colorScheme.onSurfaceVariant
        ApiStatus.KEY_MISSING -> "Key missing" to Color(0xFFFFB74D)
        ApiStatus.OFFLINE -> "Offline" to MaterialTheme.colorScheme.error
        ApiStatus.ERROR -> "Error" to MaterialTheme.colorScheme.error
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (firstRun) {
            Text("Welcome. Choose the AI provider Marvis should think with, then paste your key. Everything stays on this phone, encrypted with the Android Keystore.",
                color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProviderId.values().forEach { p ->
                FilterChip(selected = provider == p, onClick = { settings.setProvider(p); onSwitched() },
                    label = { Text(when (p) { ProviderId.OPENROUTER -> "OpenRouter"; ProviderId.GEMINI -> "Gemini"; ProviderId.GROQ -> "Groq"; ProviderId.CUSTOM -> "Custom" }) })
            }
        }
        Text(provider.label, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text(Providers.keyHint(provider), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        Text(if (activeKey.isBlank()) "No key saved" else "Saved key: ••••${activeKey.takeLast(4)}   ·   $statusText",
            color = if (activeKey.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else statusColor, fontSize = 12.sp)
        if (apiDetail.isNotBlank() && apiStatus != ApiStatus.CONNECTED) {
            Text(apiDetail, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }

        if (provider == ProviderId.CUSTOM) {
            OutlinedTextField(base, { base = it }, singleLine = true, label = { Text("Base URL (https://…/v1)") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(model, { model = it }, singleLine = true, label = { Text("Model ID") }, modifier = Modifier.fillMaxWidth())
        }
        OutlinedTextField(
            value = keyInput, onValueChange = { keyInput = it }, singleLine = true, label = { Text("API key") },
            visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { show = !show }) {
                    Icon(if (show) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Show key", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            modifier = Modifier.fillMaxWidth())

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                if (provider == ProviderId.CUSTOM) { settings.setCustomBaseUrl(base); settings.setCustomModel(model) }
                val k = keyInput.trim()
                if (k.isNotEmpty()) {
                    val looksRight = when (provider) {
                        ProviderId.OPENROUTER -> k.startsWith("sk-or-"); ProviderId.GROQ -> k.startsWith("gsk_")
                        ProviderId.GEMINI -> k.startsWith("AIza"); ProviderId.CUSTOM -> true
                    }
                    if (!looksRight) Toast.makeText(ctx, "Saved, but this doesn't look like a ${provider.label} key", Toast.LENGTH_LONG).show()
                    settings.saveApiKey(k); keyInput = ""
                }
                settings.markOnboarded()
                onTest()
            }) { Text("Save & test") }
            if (activeKey.isNotBlank()) OutlinedButton(onClick = { settings.saveApiKey(""); onSwitched() }) { Text("Remove key") }
        }
    }
}
