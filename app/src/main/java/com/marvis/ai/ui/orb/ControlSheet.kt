package com.marvis.ai.ui.orb

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marvis.ai.MarvisApp
import com.marvis.ai.ai.SettingsStore
import com.marvis.ai.core.audio.VoiceLabels
import com.marvis.ai.device.MarvisAccessibilityService
import com.marvis.ai.ui.MarvisViewModel
import com.marvis.ai.ui.UiState
import kotlinx.coroutines.delay

/** The hidden control panel (hold the orb about 1.5 s): Brain AI provider, wake word, voice, permissions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlSheet(vm: MarvisViewModel, s: UiState, firstRun: Boolean, onOpenAccessibility: () -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as MarvisApp
    val settings = app.settings
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = { settings.markOnboarded(); onDismiss() },
        sheetState = sheet,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SheetTitle("BRAIN AI")
            BrainProviderPanel(settings, s.apiStatus, s.apiDetail, onTest = vm::testConnection, onSwitched = vm::refreshStatus, firstRun = firstRun)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SheetTitle("WAKE WORD")
            WakeWordPicker(settings)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SheetTitle("VOICE")
            VoicePicker(app, settings)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SheetTitle("PERMISSIONS")
            PermissionToggles(onOpenAccessibility)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { settings.markOnboarded(); onDismiss(); vm.openSettings() }) { Text("All settings") }
                Button(onClick = { settings.markOnboarded(); onDismiss() }) { Text("Done") }
            }
            // Never let the last button hide behind the Android navigation bar.
            Spacer(Modifier.navigationBarsPadding().height(28.dp))
        }
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(text, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, letterSpacing = 3.sp, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun WakeWordPicker(settings: SettingsStore) {
    val wake by settings.wakeName.collectAsStateWithLifecycle()
    var custom by remember { mutableStateOf("") }
    Text("Say \"$wake\" to wake me.", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsStore.WAKE_PRESETS.forEach { name ->
            FilterChip(selected = wake.equals(name, ignoreCase = true), onClick = { settings.setWakeName(name) }, label = { Text(name) })
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(custom, { custom = it }, singleLine = true, label = { Text("Custom name") }, modifier = Modifier.weight(1f))
        Button(onClick = { settings.setWakeName(custom); custom = "" }, enabled = custom.isNotBlank()) { Text("Use") }
    }
}

@Composable
private fun VoicePicker(app: MarvisApp, settings: SettingsStore) {
    val current by settings.voiceName.collectAsStateWithLifecycle()
    var voices by remember { mutableStateOf(emptyList<String>()) }
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        repeat(12) {
            voices = app.brain.voiceNames()
            if (voices.isNotEmpty()) return@LaunchedEffect
            delay(500)
        }
    }
    val labels = remember(voices) { VoiceLabels.map(voices) }
    val shown = if (current.isEmpty()) "Auto (deep male voice)" else labels[current] ?: current
    Text("Marvis speaks with:", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    Column {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(shown) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = MaterialTheme.colorScheme.surfaceVariant) {
            DropdownMenuItem(text = { Text("Auto (deep male voice)", color = MaterialTheme.colorScheme.onSurface) },
                onClick = { settings.setVoiceName(""); open = false })
            voices.forEach { v ->
                DropdownMenuItem(text = { Text(labels[v] ?: v, color = MaterialTheme.colorScheme.onSurface) },
                    onClick = { settings.setVoiceName(v); open = false })
            }
        }
    }
    TextButton(onClick = { app.brain.say("Good evening. All systems are online.") }) { Text("Test voice") }
}

/** Switches that show the real state; turning one on starts the right system dialog or settings page. */
@Composable
private fun PermissionToggles(onOpenAccessibility: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }

    fun has(p: String) = ContextCompat.checkSelfPermission(ctx, p) == android.content.pm.PackageManager.PERMISSION_GRANTED
    fun page(i: Intent) { runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (tick < 0) return                                   // reads `tick` so every resume re-checks the real state

    PermRow("Microphone", has(Manifest.permission.RECORD_AUDIO)) { if (has(Manifest.permission.RECORD_AUDIO)) page(appSettings) else ask.launch(Manifest.permission.RECORD_AUDIO) }
    PermRow("Notifications", NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else page(appSettings)
    }
    PermRow("Camera (asked only for vision commands)", has(Manifest.permission.CAMERA)) { if (has(Manifest.permission.CAMERA)) page(appSettings) else ask.launch(Manifest.permission.CAMERA) }
    PermRow("Location (approximate, for weather and maps)", has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
        if (has(Manifest.permission.ACCESS_COARSE_LOCATION)) page(appSettings) else ask.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    PermRow("Floating orb (display over other apps)", Settings.canDrawOverlays(ctx)) {
        page(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")))
    }
    PermRow("Accessibility (taps, typing, scrolling)", MarvisAccessibilityService.isRunning) { onOpenAccessibility() }
    PermRow("Notification access (exact video rewind)", NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)) {
        page(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
    PermRow("Do Not Disturb access (protocol modes)", nm.isNotificationPolicyAccessGranted) { page(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
    PermRow("Change system settings (brightness)", Settings.System.canWrite(ctx)) {
        page(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")))
    }
}

@Composable
private fun PermRow(label: String, granted: Boolean, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = granted, onCheckedChange = { onToggle() })
    }
}
