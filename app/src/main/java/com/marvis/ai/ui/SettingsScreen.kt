package com.marvis.ai.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marvis.ai.MarvisApp
import com.marvis.ai.ai.ApiStatus
import com.marvis.ai.ai.SettingsStore
import com.marvis.ai.device.MarvisOverlayService
import com.marvis.ai.memory.Memory
import com.marvis.ai.memory.MemoryManager
import com.marvis.ai.memory.SaveResult
import com.marvis.ai.voice.MarvisVoiceService
import com.marvis.ai.ai.Emotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    apiStatus: ApiStatus,
    apiDetail: String,
    onTestKey: () -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as MarvisApp
    val settings = app.settings
    val savedKey by settings.apiKey.collectAsStateWithLifecycle()
    val wake by settings.wakeName.collectAsStateWithLifecycle()
    val overlayOn by settings.overlayOn.collectAsStateWithLifecycle()
    val alwaysOn by settings.alwaysOn.collectAsStateWithLifecycle()
    val speechLang by settings.speechLang.collectAsStateWithLifecycle()
    val askRepeat by settings.askRepeat.collectAsStateWithLifecycle()
    val needHey by settings.wakeNeedsHey.collectAsStateWithLifecycle()
    val liveBox by settings.liveBox.collectAsStateWithLifecycle()
    val depth by settings.voiceDepth.collectAsStateWithLifecycle()
    val smartMute by settings.smartMute.collectAsStateWithLifecycle()
    val newsProvider by settings.newsProvider.collectAsStateWithLifecycle()
    val newsKey by settings.newsKey.collectAsStateWithLifecycle()
    val githubToken by settings.githubToken.collectAsStateWithLifecycle()
    val homeCity by settings.homeCity.collectAsStateWithLifecycle()
    val farField by settings.farField.collectAsStateWithLifecycle()
    val listenMedia by settings.listenDuringMedia.collectAsStateWithLifecycle()
    val sayYes by settings.sayYes.collectAsStateWithLifecycle()
    val honorific by settings.honorific.collectAsStateWithLifecycle()
    val voiceName by settings.voiceName.collectAsStateWithLifecycle()
    val cloudCmd by settings.cloudCommands.collectAsStateWithLifecycle()

    var keyInput by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var customWake by remember { mutableStateOf("") }

    val (statusLabel, statusColor) = when (apiStatus) {
        ApiStatus.CONNECTED -> "● Connected" to Color(0xFF5CE1A0)
        ApiStatus.KEY_MISSING -> "● Key missing" to Color(0xFFFFB74D)
        ApiStatus.CHECKING -> "● Checking…" to MarvisTextDim
        ApiStatus.ERROR -> "● API error" to Color(0xFFFF5C7A)
        ApiStatus.OFFLINE -> "● Offline" to Color(0xFFFF8A65)
    }

    Column(
        Modifier.fillMaxSize().background(MarvisBgTop).systemBarsPadding()
            .verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White) }
            Text("Settings", fontSize = 20.sp, fontWeight = FontWeight.Light)
        }

        Section("OpenRouter (free tier)") {
            Text(statusLabel, color = statusColor, fontWeight = FontWeight.Medium)
            if (apiDetail.isNotBlank()) Text(apiDetail, fontSize = 12.sp, color = Color(0xFFB8C0D8))
            Text(if (savedKey.isBlank()) "No key saved" else "Saved key: ••••${savedKey.takeLast(4)}",
                fontSize = 12.sp, color = MarvisTextDim)
            OutlinedTextField(
                value = keyInput, onValueChange = { keyInput = it }, singleLine = true,
                label = { Text("Paste your free OpenRouter key (sk-or-…)") },
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showKey = !showKey }) {
                        Icon(if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Show key")
                    }
                },
                modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    if (keyInput.isNotBlank()) {
                        if (!keyInput.trim().startsWith("sk-or-")) {
                            Toast.makeText(ctx, "Saved, but OpenRouter keys normally start with sk-or-", Toast.LENGTH_LONG).show()
                        }
                        settings.saveApiKey(keyInput); keyInput = ""; onTestKey()
                    }
                }) { Text("Save key") }
                OutlinedButton(onClick = { settings.saveApiKey(""); onTestKey() }) { Text("Remove") }
                TextButton(onClick = onTestKey) { Text("Test") }
            }
            Text("Marvis is locked to OpenRouter's FREE models: the openrouter/free router for chat, and a free coding model for code help. Get a key at openrouter.ai/keys: no card and no credits needed. A free account allows about 50 AI requests a day (it resets at midnight UTC), so Marvis answers everything it can by itself: opening and closing apps, typing, scrolling, weather, news, rates and phone checks use no AI request at all.",
                fontSize = 11.sp, color = MarvisTextDim)
        }

        Section("Wake word") {
            Text(if (needHey) "Say \"Hey $wake\" to talk to me." else "Just say \"$wake\" (\"Hey $wake\" works too).", color = Color(0xFFB8C0D8))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsStore.WAKE_PRESETS.forEach { name ->
                    FilterChip(selected = wake.equals(name, ignoreCase = true),
                        onClick = { settings.setWakeName(name) }, label = { Text("Hey $name") })
                }
            }
            OutlinedTextField(value = customWake, onValueChange = { customWake = it }, singleLine = true,
                label = { Text("Custom name (one word works best)") }, modifier = Modifier.fillMaxWidth())
            Button(onClick = { settings.setWakeName(customWake); customWake = "" }, enabled = customWake.isNotBlank()) {
                Text("Use custom name")
            }
            SwitchRow("Require \"Hey\" before the name", needHey) { settings.setWakeNeedsHey(it) }
            Text("Off: the name alone wakes Marvis, but only as the first word, so \"see you Friday\" won't. Turn this on if a common word like Friday wakes it by mistake.",
                fontSize = 11.sp, color = MarvisTextDim)
        }

        Section("Speech language") {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsStore.SPEECH_LANGS.forEach { (label, tag) ->
                    FilterChip(selected = speechLang == tag, onClick = { settings.setSpeechLang(tag) }, label = { Text(label) })
                }
            }
            Text("Auto uses your phone's language and tries to detect Hindi and Japanese where the recognizer supports it. If it mishears you, pick the language you're speaking. Marvis always replies in the language you used.",
                fontSize = 11.sp, color = MarvisTextDim)
        }

        Section("Floating orb") {
            SwitchRow("Show orb over other apps", overlayOn) { setOverlay(ctx, settings, it) }
            SwitchRow("Live text box under the orb", liveBox) { settings.setLiveBox(it) }
            Text("Shows what you say and what Marvis answers. Tap the orb: mic on/off (tap while Marvis is busy = stop). Hold: arc menu. Drag: move.",
                fontSize = 12.sp, color = MarvisTextDim)
        }

        Section("Listening") {
            SwitchRow("Ask before repeating a task", askRepeat) { settings.setAskRepeat(it) }
            Text("If you say the same task more than once (\"scroll down, scroll down, scroll down\"), Marvis asks whether to do it once or several times, then how many. Saying \"3 times\" skips the question.",
                fontSize = 11.sp, color = MarvisTextDim)
            SwitchRow("Always listening for wake word", alwaysOn) {
                settings.setAlwaysOn(it)
                if (it) MarvisVoiceService.start(ctx) else MarvisVoiceService.stop(ctx)
            }
        }

        MemorySection(app.memory)

        Section("Audio & style") {
            SwitchRow("Smart-mute media while Marvis talks", smartMute) { settings.setSmartMute(it) }
            Text("Instead of pausing your video, the sound fades out while you talk to Marvis. When you finish, it fades back and the video rewinds by exactly the time it was muted. Android can't mute one app alone, so the whole media volume fades and Marvis speaks through the ALARM volume meanwhile: keep that volume up in Android's sound settings. The exact rewind needs notification access (see Permissions).",
                fontSize = 11.sp, color = MarvisTextDim)
            SwitchRow("Say \"Yes?\" after the wake word", sayYes) { settings.setSayYes(it) }
            Text("Off (default): a short chime answers the wake word, so you can speak at once and nothing is clipped.",
                fontSize = 11.sp, color = MarvisTextDim)
            var title by remember(honorific) { mutableStateOf(honorific) }
            OutlinedTextField(value = title, onValueChange = { title = it }, singleLine = true,
                label = { Text("How Marvis addresses you (\"Done sir...\")") }, modifier = Modifier.fillMaxWidth())
            Button(onClick = { settings.setHonorific(title) }) { Text("Save") }
        }

        Section("Voice") {
            Text("Deep tone: ${"%.2f".format(depth)}  (lower = deeper)", fontSize = 13.sp, color = Color(0xFFB8C0D8))
            Slider(value = depth, onValueChange = { settings.setVoiceDepth(it) }, valueRange = 0.6f..1.0f)
            var voices by remember { mutableStateOf(emptyList<String>()) }
            LaunchedEffect(Unit) {
                repeat(12) {
                    voices = app.brain.voiceNames()
                    if (voices.isNotEmpty()) return@LaunchedEffect
                    delay(500)
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = voiceName.isEmpty(), onClick = { settings.setVoiceName("") }, label = { Text("Auto (male)") })
                voices.take(12).forEach { v ->
                    FilterChip(selected = voiceName == v, onClick = { settings.setVoiceName(v) },
                        label = { Text(v.substringBefore("-local").takeLast(18)) })
                }
            }
            Text("Android doesn't say which voices are male, so Auto picks known male Google voices when they're installed. Pick another here, and install more under Android Settings > Text-to-speech.",
                fontSize = 11.sp, color = MarvisTextDim)
            OutlinedButton(onClick = { app.brain.say("Good evening. All systems are online.", Emotion.CALM) }) { Text("Test voice") }
        }

        Section("Recognition") {
            SwitchRow("Better accuracy for commands (cloud speech)", cloudCmd) { settings.setCloudCommands(it) }
            SwitchRow("Far-field mic boost (Android 13+)", farField) { settings.setFarField(it) }
            Text("Marvis captures the microphone itself with the phone's noise suppression, echo cancellation and automatic gain, plus extra gain for quiet or distant speech, and feeds that to the speech recognizer. If your phone's speech service doesn't accept it, Marvis notices after a few tries and switches back by itself.",
                fontSize = 11.sp, color = MarvisTextDim)
            SwitchRow("Keep listening for the wake word while media plays", listenMedia) { settings.setListenDuringMedia(it) }
            Text("Off (default): while a video or music plays, the microphone stays closed so listening never pauses or ducks it. It reopens by itself when the media stops, or when you tap the hologram. Turn on only if you accept that a video may pause when the mic starts.",
                fontSize = 11.sp, color = MarvisTextDim)
            Text("While you speak a command, Google's cloud speech service hears it: much better at a distance and with long sentences. Waiting for the wake word always stays on the phone. Turn off to keep all speech on the phone. For far-away use, switch on the far-field boost above.",
                fontSize = 11.sp, color = MarvisTextDim)
        }

        Section("Live data (free)") {
            Text("Weather: Open-Meteo. Facts: Wikipedia. Exchange rates: ExchangeRate-API's open endpoint. Crypto: CoinGecko. Code search: GitHub. None of these needs a key. News uses Google News RSS with no key; a free GNews or NewsData.io key gives better results. (X/Twitter's free API can't read posts, so it isn't used.) Say \"Research <topic>\" for a full report from these sources.",
                fontSize = 11.sp, color = MarvisTextDim)
            var city by remember(homeCity) { mutableStateOf(homeCity) }
            OutlinedTextField(value = city, onValueChange = { city = it }, singleLine = true,
                label = { Text("Home city for \"what's the weather\"") }, modifier = Modifier.fillMaxWidth())
            Button(onClick = { settings.setHomeCity(city) }) { Text("Save city") }

            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("rss" to "Google News (no key)", "gnews" to "GNews", "newsdata" to "NewsData.io").forEach { (id, label) ->
                    FilterChip(selected = newsProvider == id, onClick = { settings.setNewsProvider(id) }, label = { Text(label) })
                }
            }
            if (newsProvider != "rss") {
                var nk by remember { mutableStateOf("") }
                OutlinedTextField(value = nk, onValueChange = { nk = it }, singleLine = true,
                    label = { Text(if (newsKey.isBlank()) "Free ${if (newsProvider == "gnews") "GNews" else "NewsData.io"} key" else "New key (one is saved)") },
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { settings.saveNewsKey(nk); nk = "" }, enabled = nk.isNotBlank()) { Text("Save") }
                    if (newsKey.isNotBlank()) OutlinedButton(onClick = { settings.saveNewsKey("") }) { Text("Remove") }
                }
                Text("Without a key Marvis falls back to Google News RSS automatically.", fontSize = 11.sp, color = MarvisTextDim)
            }

            var gh by remember { mutableStateOf("") }
            OutlinedTextField(value = gh, onValueChange = { gh = it }, singleLine = true,
                label = { Text(if (githubToken.isBlank()) "GitHub token (optional, free)" else "New GitHub token (one is saved)") },
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { settings.saveGithubToken(gh); gh = "" }, enabled = gh.isNotBlank()) { Text("Save") }
                if (githubToken.isNotBlank()) OutlinedButton(onClick = { settings.saveGithubToken("") }) { Text("Remove") }
            }
            Text("A GitHub token needs no permissions. It only raises the code-search limit from 60 to 5000 requests an hour.", fontSize = 11.sp, color = MarvisTextDim)
        }

        SecuritySection(app.security, settings)

        VaultSection()

        Section("Permissions") {
            OutlinedButton(onClick = { openPage(ctx, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }) {
                Text("Media control: allow notification access")
            }
            Text("Lets \"pause\", \"rewind 10 seconds\" and \"next\" control YouTube, Spotify and other players exactly. Marvis reads no notifications. Without it, plain media key presses are used.",
                fontSize = 11.sp, color = MarvisTextDim)
            OutlinedButton(onClick = { openPage(ctx, Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${ctx.packageName}") }) {
                Text("Battery: don't optimise Marvis")
            }
            OutlinedButton(onClick = { openPage(ctx, Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${ctx.packageName}") }) {
                Text("Allow display over other apps")
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** 50 MB persistent memory: usage meter, a text box to write a new memory, and an editable list. */
@Composable
private fun MemorySection(memory: MemoryManager) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var limit by remember { mutableIntStateOf(20) }
    val items by remember(limit) { memory.observeRecent(limit) }.collectAsStateWithLifecycle(emptyList())
    val used by memory.observeUsedBytes().collectAsStateWithLifecycle(0L)
    val count by memory.observeCount().collectAsStateWithLifecycle(0)
    var draft by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Memory?>(null) }

    fun toast(r: SaveResult) {
        when (r) {
            SaveResult.FULL -> Toast.makeText(ctx, "Memory is full (50 MB)", Toast.LENGTH_SHORT).show()
            SaveResult.EMPTY -> Toast.makeText(ctx, "Nothing to save", Toast.LENGTH_SHORT).show()
            SaveResult.OK -> {}
        }
    }

    Section("Memory (50 MB)") {
        LinearProgressIndicator(
            progress = { (used.toFloat() / MemoryManager.CAPACITY_BYTES).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
        Text("${formatBytes(used)} of 50 MB used · $count notes", fontSize = 12.sp, color = MarvisTextDim)
        Text("Say \"Remember this\" or \"Ye memory me save karo\" and Marvis saves it. You can also write notes here.",
            fontSize = 12.sp, color = MarvisTextDim)
        OutlinedTextField(
            value = draft, onValueChange = { draft = it },
            label = { Text("Write a memory") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            val t = draft
            scope.launch { val r = memory.add(t); if (r == SaveResult.OK) draft = "" else toast(r) }
        }, enabled = draft.isNotBlank()) { Text("Save memory") }

        items.forEach { m ->
            Row(
                Modifier.fillMaxWidth().background(Color(0x14FFFFFF), RoundedCornerShape(12.dp)).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(m.text, Modifier.weight(1f).padding(vertical = 10.dp), fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = { editing = m }) { Icon(Icons.Rounded.Edit, "Edit", tint = MarvisTextDim) }
                IconButton(onClick = { scope.launch { memory.delete(m.id) } }) { Icon(Icons.Rounded.Delete, "Delete", tint = Color(0xFFFF8A80)) }
            }
        }
        if (items.size >= limit) TextButton(onClick = { limit += 20 }) { Text("Show more") }
    }

    editing?.let { m ->
        var text by remember(m.id) { mutableStateOf(m.text) }
        AlertDialog(
            onDismissRequest = { editing = null },
            containerColor = MarvisSurface,
            title = { Text("Edit memory") },
            text = { OutlinedTextField(value = text, onValueChange = { text = it }, minLines = 4, maxLines = 12, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                TextButton(onClick = { scope.launch { toast(memory.update(m.id, text)); editing = null } }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } })
    }
}

@Composable
internal fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 14.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(MarvisSurface, RoundedCornerShape(16.dp))
            .border(1.dp, Color(0x332EE6D6), RoundedCornerShape(16.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(title.uppercase(), fontFamily = FontFamily.Monospace, fontSize = 12.sp, letterSpacing = 2.sp, color = Color(0xFF2EE6D6))
        content()
    }
}

private fun formatBytes(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
    else -> "%.2f MB".format(b / 1024.0 / 1024.0)
}

private fun openPage(ctx: Context, action: String, data: String? = null) {
    val i = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (data != null) i.data = Uri.parse(data)
    ctx.startActivity(i)
}

private fun setOverlay(ctx: Context, settings: SettingsStore, on: Boolean) {
    if (on && !Settings.canDrawOverlays(ctx)) {
        openPage(ctx, Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${ctx.packageName}")
        Toast.makeText(ctx, "Allow display over other apps, then turn the orb on again", Toast.LENGTH_LONG).show()
        return
    }
    settings.setOverlayOn(on)
    if (on) MarvisOverlayService.start(ctx) else MarvisOverlayService.stop(ctx)
}
