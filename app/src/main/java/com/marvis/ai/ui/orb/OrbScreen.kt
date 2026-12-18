package com.marvis.ai.ui.orb

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marvis.ai.MarvisApp
import com.marvis.ai.ai.ApiStatus
import com.marvis.ai.ai.Role
import com.marvis.ai.core.RuntimeLog
import com.marvis.ai.core.audio.SpeechLevel
import com.marvis.ai.ui.MarvisViewModel
import com.marvis.ai.ui.UiState
import com.marvis.ai.voice.VoiceMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

/** Process-wide: the boot sequence and the greeting play once per launch, not on every rotation or return. */
private object BootState { var played = false }

private const val HOLD_MS = 1500L

/**
 * Minimal portrait home: borderless header, the golden orb, a status line with a slim waveform, and a live runtime log.
 * No cards, no Settings button. Hold the orb about 1.5 s for the control panel. Tap it to talk, or to stop.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrbScreen(vm: MarvisViewModel, s: UiState, onOpenAccessibility: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as MarvisApp
    val settings = app.settings
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val now by rememberUpdatedState(s)

    var sheetOpen by remember { mutableStateOf(false) }
    var chatOpen by remember { mutableStateOf(false) }
    var welcome by remember { mutableStateOf(false) }
    val boot = remember { Animatable(if (BootState.played) 1f else 0f) }
    val hold = remember { Animatable(0f) }
    val onboarded by settings.onboarded.collectAsStateWithLifecycle()
    val key by settings.apiKey.collectAsStateWithLifecycle()

    // Launch sequence: about 1.2 s of animation, a short welcome status, a spoken greeting, then normal listening.
    LaunchedEffect(Unit) {
        if (!BootState.played) {
            BootState.played = true
            welcome = true
            boot.animateTo(1f, tween(1200, easing = FastOutSlowInEasing))
            vm.welcome()
            delay(2200)
            welcome = false
        }
    }
    // First run: no provider chosen yet, so open the panel by itself once the orb has formed.
    LaunchedEffect(onboarded, key, boot.value >= 1f) {
        if (!onboarded && key.isBlank() && boot.value >= 1f) { delay(600); sheetOpen = true }
    }

    val level: () -> Float = {
        val cur = now
        if (cur.speaking) SpeechLevel.sample() else cur.level
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            TopBar(s.apiStatus)

            // The orb. Tap = talk / stop. Hold about 1.5 s = control panel.
            Box(
                Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown()
                        scope.launch { hold.snapTo(0f); hold.animateTo(1f, tween(HOLD_MS.toInt(), easing = LinearEasing)) }
                        var cancelled = false
                        val up = withTimeoutOrNull(HOLD_MS) {
                            val u = waitForUpOrCancellation()
                            if (u == null) cancelled = true
                            u
                        }
                        scope.launch { hold.snapTo(0f) }
                        when {
                            up != null -> vm.onOrbTap()
                            !cancelled -> {                                   // held long enough
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                sheetOpen = true
                                waitForUpOrCancellation()
                            }
                        }
                    }
                },
                contentAlignment = Alignment.Center
            ) {
                GoldenOrb(level = level, boot = boot.value, hold = hold.value, modifier = Modifier.fillMaxSize())
            }

            StatusBlock(s, welcome, level)
            Spacer(Modifier.height(10.dp))
            LastReply(s) { chatOpen = true }
            Spacer(Modifier.height(10.dp))
            RuntimeLogView()
            Spacer(Modifier.height(28.dp))                                   // keeps the log clear of the navigation bar
        }
    }

    if (sheetOpen) ControlSheet(vm, s, firstRun = !onboarded && key.isBlank(), onOpenAccessibility = onOpenAccessibility) { sheetOpen = false }
    if (chatOpen) ConversationSheet(s) { chatOpen = false }
}

@Composable
private fun TopBar(status: ApiStatus) {
    val online = status == ApiStatus.CONNECTED
    val checking = status == ApiStatus.CHECKING
    val color = if (online) MaterialTheme.colorScheme.primary else if (checking) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
    Row(Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("MARVIS", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp, fontWeight = FontWeight.Medium,
            letterSpacing = 7.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
        Box(Modifier.size(14.dp).drawBehind {
            drawCircle(color.copy(alpha = 0.22f), radius = size.minDimension / 2)
            drawCircle(color, radius = size.minDimension / 4.2f)
        })
        Spacer(Modifier.width(8.dp))
        Text(if (online) "ONLINE" else if (checking) "…" else "OFFLINE", color = color, fontSize = 11.sp, letterSpacing = 2.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun StatusBlock(s: UiState, welcome: Boolean, level: () -> Float) {
    val text = when {
        welcome -> "WELCOME BACK"
        s.speaking -> "SPEAKING…"
        s.working -> "WORKING…"
        s.voice.mode == VoiceMode.MEDIA -> "MIC PAUSED · MEDIA PLAYING"
        !s.micOn -> "MIC OFF"
        s.voice.mode == VoiceMode.OFF -> "TAP THE ORB TO TALK"
        else -> "LISTENING…"
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Waveform(level, Modifier.width(170.dp).height(30.dp))
        Spacer(Modifier.height(10.dp))
        Text(text, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp, letterSpacing = 4.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(6.dp))
        Text("Hold orb for settings", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
    }
}

/** A slim golden waveform: 26 bars that follow the current loudness. */
@Composable
private fun Waveform(level: () -> Float, modifier: Modifier) {
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { while (true) withFrameNanos { frame = it } }
    val gold = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val t = frame / 1_000_000_000f
        val amp = level().coerceIn(0f, 1f)
        val n = 26
        val gap = size.width / n
        for (i in 0 until n) {
            val wave = abs(sin(t * 3.1f + i * 0.55f)) * 0.55f + abs(sin(t * 1.7f + i * 0.9f)) * 0.45f
            val h = (size.height * (0.10f + 0.90f * amp * wave)).coerceAtLeast(2f)
            val x = gap * (i + 0.5f)
            drawLine(gold.copy(alpha = 0.35f + 0.55f * amp), Offset(x, size.height / 2 - h / 2), Offset(x, size.height / 2 + h / 2), 3f, StrokeCap.Round)
        }
    }
}

/** The latest thing Marvis said. Tap to open the whole conversation. */
@Composable
private fun LastReply(s: UiState, onClick: () -> Unit) {
    val last = s.messages.lastOrNull { it.role == Role.ASSISTANT } ?: return
    Text(
        last.text, color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.92f), fontSize = 13.sp, maxLines = 3,
        overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 30.dp)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick))
}

/** Slim, translucent, auto-scrolling log of what the agent is doing right now (3-4 lines). Never shows private content. */
@Composable
private fun RuntimeLogView() {
    val lines by RuntimeLog.lines.collectAsStateWithLifecycle()
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val shown = lines.takeLast(4)
    Column(
        Modifier.padding(horizontal = 20.dp).fillMaxWidth().height(86.dp).clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.Bottom
    ) {
        if (shown.isEmpty()) Text("agent log: idle", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        shown.forEachIndexed { i, l ->
            val newest = i == shown.lastIndex
            Text("${fmt.format(Date(l.ts))}  ${l.tag.uppercase().take(8).padEnd(8)} ${l.text}",
                color = if (newest) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationSheet(s: UiState, onDismiss: () -> Unit) {
    val list = rememberLazyListState()
    LaunchedEffect(s.messages.size) { if (s.messages.isNotEmpty()) list.scrollToItem(s.messages.lastIndex) }
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text("CONVERSATION", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, letterSpacing = 3.sp)
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(s.messages, key = { it.id }) { m ->
                    val who = when (m.role) { Role.USER -> "YOU"; Role.ASSISTANT -> "MARVIS"; else -> "SYS" }
                    Text("$who  ${m.text}", color = if (m.role == Role.SYSTEM) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                }
            }
            Spacer(Modifier.navigationBarsPadding().height(28.dp))
        }
    }
}
