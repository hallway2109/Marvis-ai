package com.marvis.ai.ai

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import com.marvis.ai.MarvisRuntime
import com.marvis.ai.device.ActionRouter
import com.marvis.ai.device.AppForeground
import com.marvis.ai.device.MarvisAccessibilityService
import com.marvis.ai.device.ScreenCaptureHelper
import com.marvis.ai.MainActivity
import com.marvis.ai.MarvisApp
import android.net.Uri
import android.util.Base64
import com.marvis.ai.core.RuntimeLog
import com.marvis.ai.core.automation.AgentIntent
import com.marvis.ai.core.automation.AgentParser
import com.marvis.ai.core.automation.Launcher
import com.marvis.ai.core.automation.LocationHelper
import com.marvis.ai.core.automation.ProtocolModes
import com.marvis.ai.core.automation.VisionBridge
import com.marvis.ai.core.automation.VisionMode
import com.marvis.ai.core.automation.WatchLearn
import com.marvis.ai.core.security.SkillVault
import com.marvis.ai.core.skills.SkillEngine
import com.marvis.ai.core.skills.SkillRouter
import com.marvis.ai.core.network.ApiException
import com.marvis.ai.core.network.BrainClient
import com.marvis.ai.core.network.Turn
import com.marvis.ai.device.ActionResult
import com.marvis.ai.device.Diagnostics
import com.marvis.ai.device.Troubleshooter
import com.marvis.ai.live.FreeApis
import com.marvis.ai.security.VaultEntry
import com.marvis.ai.ui.VaultEntryActivity
import com.marvis.ai.device.SystemCleaner
import com.marvis.ai.device.UnlockController
import com.marvis.ai.hologram.HoloEvent
import com.marvis.ai.hologram.HoloSubject
import com.marvis.ai.hologram.HologramBus
import com.marvis.ai.research.ResearchEngine
import com.marvis.ai.memory.MemoryManager
import com.marvis.ai.memory.SaveResult
import com.marvis.ai.security.SecurityStore
import com.marvis.ai.voice.TtsManager
import com.marvis.ai.voice.VoiceBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.roundToInt
import java.time.format.DateTimeFormatter

enum class Role { USER, ASSISTANT, SYSTEM }
data class ChatMessage(val id: Long, val role: Role, val text: String, val emotion: Emotion? = null)
enum class ApiStatus { KEY_MISSING, CHECKING, CONNECTED, OFFLINE, ERROR }

data class BrainState(
    val messages: List<ChatMessage> = emptyList(),
    /** Internal only: a command is running (tap = stop). It is never shown as a "thinking" state. */
    val working: Boolean = false,
    val speaking: Boolean = false,
    val emotion: Emotion = Emotion.CALM,
    val apiStatus: ApiStatus = ApiStatus.CHECKING,
    val apiDetail: String = "",
)

/**
 * The single mind of Marvis (one per process).
 *
 *  - Repeat guard: a task said several times is not run several times; Marvis asks "once or several times?".
 *  - Secret voice code: unlocking the phone, and (optionally) sending messages or email, first need the user's
 *    spoken secret code. The spoken code is checked locally, never shown in the captions, never stored in the chat
 *    history and never sent to the AI. A wrong code gets "Denied request" and the task is aborted.
 *  - Unlocking is started ONLY by the user's own spoken command. The AI model can't trigger it.
 *  - [cancelAll] is the stop button for everything: running turn, HTTP call, speech and pending questions.
 */
class MarvisBrain(
    ctx: Context,
    private val settings: SettingsStore,
    private val memory: MemoryManager,
    private val security: SecurityStore,
) {
    companion object {
        private const val MAX_REPEAT = 10
        private const val REPEAT_WINDOW_MS = 60_000L
        private const val ANSWER_WINDOW_MS = 25_000L
        private const val SECRET_WINDOW_MS = 25_000L
        private val REPEATABLE = setOf("scroll", "tap", "tap_text", "system", "media")
        /** Physical / system actions: run silently, then say "Done sir, anything else?" (no talking before). */
        private val SILENT = setOf("scroll", "media", "tap", "tap_text", "type", "system", "rotate", "wifi", "bluetooth", "mobile_data", "open_shorts", "close_app")
    }

    private enum class Stage { MODE, COUNT }
    private class Pending(val command: String, val stage: Stage, val until: Long)
    private class SecureChallenge(val result: CompletableDeferred<Boolean>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private val repo = BrainClient(settings)
    private val engine = AIIntelligenceEngine(settings, memory)
    private val router = ActionRouter(ctx)
    private val unlocker = UnlockController(ctx, security)
    private val cleaner = SystemCleaner(ctx)
    private val skillVault = SkillVault(ctx)
    private val free = FreeApis(settings, skillVault)
    private val skills = SkillEngine(ctx, skillVault, repo, free)
    private val locator = LocationHelper(ctx, free)
    private val protocols = ProtocolModes(ctx, settings) { name -> router.packageFor(name) }
    private val diag = Diagnostics(ctx)
    private val trouble = Troubleshooter(ctx, diag)
    private val research = ResearchEngine(repo, free)
    private val appCtx = ctx.applicationContext
    private val history = mutableListOf<Turn>()
    private var nextId = 0L

    private var pending: Pending? = null
    private var pendingTimeout: Job? = null
    private var currentTurn: Job? = null          // the foreground command; a new command takes it over
    private var currentTurnQuick = false
    private var recheckJob: Job? = null
    private var secure: SecureChallenge? = null
    private var lastTask: String? = null
    private var lastTaskAt = 0L
    private val activeTasks = HashSet<String>()

    private val _state = MutableStateFlow(BrainState())
    val state: StateFlow<BrainState> = _state.asStateFlow()

    /** True while Marvis waits for an answer (repeat question or secret code): no wake word needed. */
    private val _awaiting = MutableStateFlow(false)
    val awaitingAnswer: StateFlow<Boolean> = _awaiting.asStateFlow()

    /** True while waiting for the secret code: the voice service hides live captions so the code never shows. */
    private val _awaitingSecret = MutableStateFlow(false)
    val awaitingSecret: StateFlow<Boolean> = _awaitingSecret.asStateFlow()

    private val activities = LinkedHashMap<String, String>()
    private val _activity = MutableStateFlow<String?>(null)
    /** What Marvis is doing in the background right now. The floating mini hologram shows it. */
    val activity: StateFlow<String?> = _activity.asStateFlow()

    private fun setActivity(key: String, text: String?) {
        synchronized(activities) {
            if (text == null) activities.remove(key) else { if (activities[key] != text) RuntimeLog.add(key, text); activities[key] = text }
            _activity.value = activities.values.joinToString(" · ").ifBlank { null }
        }
    }

    fun note(text: String) { addMessage(Role.SYSTEM, text); RuntimeLog.add("note", text) }

    private val tts = TtsManager(
        ctx,
        depth = { settings.voiceDepth.value },
        preferredVoice = { settings.voiceName.value },
        onWillSpeak = { smart.engage() },                 // fade the media down before Marvis talks
        useAlarmStream = { smart.isMuted },               // so Marvis stays audible while the media is muted
    ) { speaking, emo ->
        _state.update { it.copy(speaking = speaking, emotion = emo ?: it.emotion) }
        if (!speaking) smart.release()                    // conversation over: restore the media and rewind
    }
    private val smart get() = (appCtx as MarvisApp).smartAudio

    val lang: Lang get() = engine.lang

    init { refreshStatus() }

    // ---------------- public API ----------------

    fun ask(text: String) {
        val t = text.trim()
        if (t.isEmpty() || !MarvisRuntime.active) return
        if (engine.quickActions(t) == null && engine.isStop(t)) { cancelAll(); return }

        // 0. Secret code answer: handled here, never echoed, never stored, never sent to the AI.
        val c = secure
        if (c != null) { checkSecret(c, t); return }

        // 1. "Once or several times?" answer
        val p = pending
        if (p != null) {
            if (System.currentTimeMillis() <= p.until && handleRepeatAnswer(p, t)) return
            clearPending()
        }

        // 2. "Unlock my device": only the user's own words can start this.
        if (engine.isUnlockCommand(t)) {
            val lang = engine.detect(t)
            addMessage(Role.USER, t)
            scope.launch { mutex.withLock { unlockFlow(lang) } }
            return
        }

        // 2b. Research and "clean up background apps": started right here, no model round-trip.
        engine.researchTopic(t)?.let { topic -> startResearch(t, topic); return }
        if (engine.isCleanCommand(t)) { cleanFlow(t); return }
        engine.hologramSubject(t)?.let { subject -> startHologram(t, subject); return }
        if (engine.isCloseHologram(t)) { HologramBus.events.tryEmit(HoloEvent.Close); return }

        // Physical and utility actions (scroll, media, toggles, navigation, video) run AT ONCE with no questions.
        // Words repeated inside one command collapse into ONE run unless you give a count ("3 times").
        val first = engine.analyzeRepeat(t)
        val core = first.command.ifBlank { t }
        if (engine.quickActions(core) != null || engine.videoAction(core) != null) {
            launchTurn(core, first.explicitCount ?: 1)
            return
        }

        // 3. Repeated tasks
        if (engine.isTaskLike(t)) {
            val info = engine.analyzeRepeat(t)
            val norm = engine.normalizeTask(info.command)

            val explicit = info.explicitCount
            if (explicit != null) { addMessage(Role.USER, t); launchTurn(info.command, explicit, echoUser = false); return }

            if (!settings.askRepeat.value) { launchTurn(t, 1); return }
            if (norm in activeTasks) return

            val again = lastTask?.let { engine.sameTask(it, norm) } == true &&
                System.currentTimeMillis() - lastTaskAt < REPEAT_WINDOW_MS
            if (info.occurrences >= 2 || again) { askHowOften(t, info.command); return }
        }
        launchTurn(t, 1)
    }

    fun cancelAll() {
        clearPending()
        secure?.result?.complete(false)
        activeTasks.clear()
        scope.coroutineContext.cancelChildren()
        tts.stop()
        _state.update { it.copy(working = false) }
    }

    fun say(text: String, emotion: Emotion = Emotion.NEUTRAL) {
        if (!MarvisRuntime.active) return
        tts.speak(listOf(Segment(emotion, text)), locale = engine.lang.locale)
    }

    fun sayPhrase(p: Phrase, emotion: Emotion = Emotion.NEUTRAL) = say(engine.phrase(p), emotion)

    fun isStopCommand(text: String) = engine.isStop(text)

    /** Is this the "unlock my device" phrase, with voice unlock switched on? (Lets it work without the wake word.) */
    fun isUnlockPhrase(text: String) = security.voiceUnlockEnabled.value && engine.isUnlockCommand(text)
    fun stopSpeaking() = tts.stop()
    fun voiceNames(): List<String> = tts.voiceNames()

    /** Checks the key and the account, then sets ONE clear state: no key / offline / key rejected / free model only / online. */
    fun refreshStatus() { scope.launch { checkStatus() } }

    private suspend fun checkStatus() {
        if (settings.apiKey.value.isBlank()) {
            setApi(ApiStatus.KEY_MISSING, "Hold the orb to choose a Brain AI provider and add a key")
            return
        }
        _state.update { it.copy(apiStatus = ApiStatus.CHECKING, apiDetail = "") }
        try {
            repo.keyInfo()
            setApi(ApiStatus.CONNECTED, "")
        } catch (e: ApiException) {
            when (e.kind) {
                ApiException.Kind.NETWORK -> setApi(ApiStatus.OFFLINE, friendly(e))
                ApiException.Kind.AUTH -> setApi(ApiStatus.ERROR, "${settings.provider.value.label} rejected the API key. Hold the orb to check it.")
                else -> setApi(ApiStatus.ERROR, friendly(e))
            }
            scheduleRecheck()
        }
    }

    private fun setApi(status: ApiStatus, detail: String) = _state.update { it.copy(apiStatus = status, apiDetail = detail) }

    /** After a failure, look again in 20 seconds so a dropped connection recovers by itself. */
    private fun scheduleRecheck() {
        recheckJob?.cancel()
        recheckJob = scope.launch {
            delay(20_000)
            val st = _state.value.apiStatus
            if (st == ApiStatus.OFFLINE || st == ApiStatus.ERROR) checkStatus()
        }
    }

    /** Settings > Test: key check plus a real one-word call to the model, with a clear result in the captions. */
    fun verifyConnection() {
        scope.launch {
            checkStatus()
            val st = _state.value.apiStatus
            if (st != ApiStatus.CONNECTED) {
                addMessage(Role.SYSTEM, "Connection test failed: ${_state.value.apiDetail.ifBlank { "unknown problem" }}")
                return@launch
            }
            try {
                val c = repo.ask("Reply with the single word OK.", "ping", maxTokens = 8, effort = "low")
                addMessage(Role.SYSTEM, "Connection test passed: ${c.model.ifBlank { "the model" }} answered.")
            } catch (e: ApiException) {
                setApi(if (e.kind == ApiException.Kind.NETWORK) ApiStatus.OFFLINE else ApiStatus.ERROR, friendly(e))
                addMessage(Role.SYSTEM, "Connection test failed: ${friendly(e)}")
            }
        }
    }

    // ---------------- secret code + unlock ----------------

    /**
     * Settings > "Test unlock": locks the phone, waits, then runs the unlock. It skips the spoken secret code
     * because it can only be started from inside the app while the phone is already unlocked and in your hand.
     */
    fun testUnlock() {
        scope.launch {
            mutex.withLock {
                val lang = engine.lang
                val s = MarvisAccessibilityService.instance
                when {
                    !security.unlockReady() -> reply("[concerned] Save your lock code or pattern first.", lang)
                    s == null -> reply("[concerned] Turn on the Accessibility service for Marvis first.", lang)
                    else -> {
                        addMessage(Role.SYSTEM, "Testing unlock: locking the phone now")
                        s.global("lock_screen")
                        delay(3500)
                        val r = unlocker.unlock()
                        reply(if (r.ok) "[happy] Unlock test worked." else "[concerned] Unlock test failed: ${r.message}.", lang)
                    }
                }
            }
        }
    }


    private suspend fun unlockFlow(lang: Lang) {
        when {
            !security.available -> reply("[concerned] Secure storage isn't available on this phone, so voice unlock is off.", lang)
            !security.voiceUnlockEnabled.value -> reply("[concerned] Voice unlock is turned off. Turn it on in Settings under Security.", lang)
            !security.hasSecret.value -> reply("[concerned] Set your secret voice code in Settings first.", lang)
            !security.unlockReady() -> reply("[concerned] Save your lock code or pattern in Settings first.", lang)
            else -> {
                if (!requireSecret(lang)) return
                val r = unlocker.unlock()
                reply(if (r.ok) "[happy] ${r.message.replaceFirstChar { it.uppercase() }}." else "[concerned] Sorry, ${r.message}.", lang)
            }
        }
    }

    /**
     * Asks for the secret code and waits for the spoken answer.
     * @return true only if the code was right. On a wrong code Marvis says "Denied request" and the caller must abort.
     */
    private suspend fun requireSecret(lang: Lang): Boolean {
        val wait = security.lockoutRemainingMs()
        if (wait > 0) {
            val mins = (wait / 60_000L) + 1
            addMessage(Role.SYSTEM, "Denied request")
            tts.speak(listOf(Segment(Emotion.CONCERNED, "Denied request. Too many wrong codes. Try again in $mins minutes.")), flush = true)
            return false
        }
        val c = SecureChallenge(CompletableDeferred())
        secure = c
        _awaitingSecret.value = true
        _awaiting.value = true

        val prompt = engine.phrase(Phrase.SECRET_PROMPT, lang)
        addMessage(Role.ASSISTANT, prompt, Emotion.CALM)
        tts.speak(listOf(Segment(Emotion.CALM, prompt)), flush = true, locale = lang.locale)

        val ok = try {
            withTimeoutOrNull(SECRET_WINDOW_MS) { c.result.await() }
        } finally {
            secure = null
            _awaitingSecret.value = false
            _awaiting.value = pending != null
        }
        if (ok == null) {
            addMessage(Role.SYSTEM, "No code heard. Cancelled.")
            tts.speak(listOf(Segment(Emotion.CALM, "No code heard. Cancelled.")), flush = false)
            return false
        }
        return ok
    }

    private fun checkSecret(c: SecureChallenge, spoken: String) {
        if (security.verifySecret(spoken)) {
            security.resetFailures()
            addMessage(Role.SYSTEM, "Code accepted")
            c.result.complete(true)
        } else {
            security.recordFailure()
            addMessage(Role.SYSTEM, "Denied request")
            tts.speak(listOf(Segment(Emotion.CONCERNED, "Denied request")), flush = true)
            c.result.complete(false)
        }
    }

    // ---------------- repeat guard ----------------

    private fun askHowOften(original: String, command: String) {
        val lang = engine.detect(original)
        addMessage(Role.USER, original)
        setPending(Pending(command, Stage.MODE, System.currentTimeMillis() + ANSWER_WINDOW_MS))
        val q = engine.phrase(Phrase.REPEAT_ASK, lang)
        addMessage(Role.ASSISTANT, q, Emotion.FRIENDLY)
        tts.speak(listOf(Segment(Emotion.FRIENDLY, q)), flush = true, locale = lang.locale)
    }

    private fun handleRepeatAnswer(p: Pending, t: String): Boolean {
        val lang = engine.detect(t)
        val answer = engine.parseRepeatAnswer(t)
        when (p.stage) {
            Stage.MODE -> when (answer) {
                is RepeatAnswer.Once -> { addMessage(Role.USER, t); clearPending(); launchTurn(p.command, 1, echoUser = false) }
                is RepeatAnswer.Count -> { addMessage(Role.USER, t); clearPending(); launchTurn(p.command, answer.n, echoUser = false) }
                is RepeatAnswer.Multi -> {
                    addMessage(Role.USER, t)
                    setPending(Pending(p.command, Stage.COUNT, System.currentTimeMillis() + ANSWER_WINDOW_MS))
                    val q = engine.phrase(Phrase.HOW_MANY, lang)
                    addMessage(Role.ASSISTANT, q, Emotion.FRIENDLY)
                    tts.speak(listOf(Segment(Emotion.FRIENDLY, q)), flush = true, locale = lang.locale)
                }
                is RepeatAnswer.Unknown -> return false
            }
            Stage.COUNT -> when (answer) {
                is RepeatAnswer.Count -> { addMessage(Role.USER, t); clearPending(); launchTurn(p.command, answer.n, echoUser = false) }
                is RepeatAnswer.Once -> { addMessage(Role.USER, t); clearPending(); launchTurn(p.command, 1, echoUser = false) }
                is RepeatAnswer.Multi -> { addMessage(Role.USER, t); clearPending(); launchTurn(p.command, 3, echoUser = false) }
                is RepeatAnswer.Unknown -> return false
            }
        }
        return true
    }

    private fun setPending(p: Pending) {
        pendingTimeout?.cancel()
        pending = p
        _awaiting.value = true
        pendingTimeout = scope.launch {
            delay(ANSWER_WINDOW_MS)
            if (pending === p) clearPending()
        }
    }

    private fun clearPending() {
        pendingTimeout?.cancel()
        pendingTimeout = null
        pending = null
        _awaiting.value = secure != null
    }

    /**
     * Starts a command. A NEW command always takes over: a running long turn (AI thinking, a multi-step action) is
     * killed at once (its HTTP call, its speech, its steps) and the new one starts straight away. A short quick action
     * (a scroll) is allowed to finish its fraction of a second first.
     */
    private fun launchTurn(command: String, times: Int, echoUser: Boolean = true) {
        val n = times.coerceIn(1, MAX_REPEAT)
        if (times > MAX_REPEAT) addMessage(Role.SYSTEM, "I'll repeat it at most $MAX_REPEAT times.")
        val task = engine.isTaskLike(command)
        val norm = engine.normalizeTask(command)
        if (task) activeTasks += norm

        val prev = currentTurn
        val prevQuick = currentTurnQuick
        if (prev != null && prev.isActive && !prevQuick) tts.stop()          // silence the one being replaced, right now
        currentTurnQuick = engine.quickActions(command) != null
        currentTurn = scope.launch {
            try {
                if (prev != null && prev.isActive) { if (prevQuick) prev.join() else prev.cancelAndJoin() }
                mutex.withLock { turn(command, n, echoUser) }
            } finally {
                if (task) activeTasks.remove(norm)
            }
        }
    }

    // ---------------- one turn ----------------

    private suspend fun turn(userText: String, repeat: Int, echoUser: Boolean) {
        val lang = engine.detect(userText)
        if (echoUser) addMessage(Role.USER, userText)
        if (engine.isTaskLike(userText)) {
            lastTask = engine.normalizeTask(userText)
            lastTaskAt = System.currentTimeMillis()
        }
        if (repeat > 1) addMessage(Role.SYSTEM, "Doing it $repeat times")

        // The password vault: only the user's own spoken words can reach it, never the AI model.
        Intents.vault(userText)?.let { handleVault(it, lang); return }

        engine.memoryRequest(userText)?.let { handleMemory(it, lang); return }

        // Greetings and simple facts are answered on the spot: no network, no delay.
        engine.quickReply(userText, lang)?.let { quick ->
            history += Turn("user", userText)
            history += Turn("assistant", quick)
            reply(quick, lang)
            return
        }

        // Open / close apps, type, scroll, pause, rewind, shorts, toggles: executed at once with no AI call.
        engine.quickActions(userText)?.let { actions -> runQuick(actions, repeat, userText, lang); return }
        engine.videoAction(userText)?.let { action -> runQuick(listOf(action), repeat, userText, lang, announce = true); return }

        // Agent features: protocol modes, Watch & Learn, smart clipboard, camera vision. All parsed locally, never by the AI.
        AgentParser.parse(userText)?.let { if (handleAgent(it, lang)) return }
        // A skill named inline ("humanize: ..." or a YouTube link plus "summarize"): only that one skill is decrypted.
        SkillRouter.inline(userText)?.let { (id, payload) -> handleInlineSkill(id, payload, lang); return }

        // Weather, news, exchange rates, GitHub, phone diagnostics, troubleshooting: free sources, no AI call.
        Intents.live(userText)?.let { handleLive(it, lang); return }

        val coding = Intents.coding(userText)
        val vision = coding == null && engine.wantsVision(userText)

        _state.update { it.copy(working = true) }
        try {
            if (settings.apiKey.value.isBlank()) {
                setApi(ApiStatus.KEY_MISSING, "Add a Brain AI key")
                reply("[concerned] I need a Brain AI key first. Hold the orb for a moment, choose a provider and paste your key.", lang)
                return
            }

            // Full-screen vision happens by itself when the question is about the screen.
            var shot: String? = null
            if (vision) {
                AppForeground.ensureBackground()
                shot = ScreenCaptureHelper.captureJpegBase64()
                if (shot == null) addMessage(Role.SYSTEM, "I can't see the screen. Turn on the Accessibility service for Marvis.")
            }

            // What the model receives: your words, plus screen text for code help, or fresh free-source facts for news-like questions.
            var content = userText
            if (coding?.useScreen == true) {
                AppForeground.ensureBackground()
                delay(300)
                val screen = withContext(Dispatchers.Default) { MarvisAccessibilityService.instance?.dumpScreenText(5000).orEmpty() }
                content += if (screen.isNotBlank()) "\n\n[Text currently on the user's screen]\n$screen"
                           else "\n\n[The screen text could not be read: the Accessibility service is off.]"
            } else if (coding == null && engine.needsSearch(userText)) {
                val live = free.liveContext(userText)
                if (live.isNotBlank()) content += "\n\n[Fresh facts from free sources. Use them if relevant and say they come from recent headlines.]\n$live"
            }
            history.forEachIndexed { i, t -> if (t.imageB64 != null) history[i] = t.copy(imageB64 = null) }
            history += Turn("user", content, shot)

            var pendingShot: String? = null
            var round = 0
            while (true) {
                trimHistory()
                val now = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, yyyy-MM-dd HH:mm (zzzz)"))
                val system = engine.systemPrompt(now, MarvisAccessibilityService.currentPackage, userText) +
                    if (coding != null) "\n\n" + SystemPrompt.CODING_NOTE else ""
                val completion = repo.complete(
                    if (coding != null || round > 0) history else window(8),     // simple questions send less history = faster
                    system,
                    maxTokens = engine.answerTokens(userText, vision, coding != null),
                    effort = "low",
                    coding = coding != null,
                )
                _state.update { it.copy(apiStatus = ApiStatus.CONNECTED, apiDetail = "") }

                val cleaned = engine.finalize(completion)
                history += Turn("assistant", cleaned)
                val parsed = ReplyParser.parse(cleaned)
                engine.noteReplyLang(parsed.lang)
                val needsData = parsed.actions.any { it.str("a") in setOf("read_screen", "list_reminders", "look") }
                val speakNow = !needsData || round >= 1

                if (speakNow && parsed.display.isNotBlank()) {
                    addMessage(Role.ASSISTANT, parsed.display, parsed.segments.firstOrNull()?.emotion)
                    if (coding != null) copyCode(parsed.display)
                    if (parsed.actions.isEmpty()) tts.speak(spokenSegments(parsed.segments, coding != null), flush = false, locale = engine.localeFor(parsed, lang))
                }

                val data = StringBuilder()
                val announcer: Announcer = { step, arg -> announce(engine.stepText(step, arg, lang), lang) }
                val done = ArrayList<Pair<JSONObject, ActionResult>>()
                var failed = false

                for (a in collapseDuplicates(parsed.actions)) {
                    val name = a.str("a")

                    if (name == "research") {                         // runs in the background, reports back when done
                        val topic = a.str("topic")
                        if (topic.isNotBlank()) startResearch(userText, topic, echo = false)
                        continue
                    }
                    if (name == "look") {                             // the model asks to see the screen
                        AppForeground.ensureBackground()
                        pendingShot = ScreenCaptureHelper.captureJpegBase64()
                        data.append("look: ").append(if (pendingShot != null) "screenshot attached" else "failed, the Accessibility service is off").append('\n')
                        continue
                    }

                    // Sensitive: sending a message or email needs the secret code first (when one is set).
                    if (router.willSend(a, userText) && security.requireCodeForSend.value && security.hasSecret.value) {
                        if (!requireSecret(lang)) {
                            addMessage(Role.SYSTEM, "Send cancelled")
                            failed = true
                            continue
                        }
                    }

                    val times = if (repeat > 1 && name in REPEATABLE) repeat else 1
                    if (repeat > 1 && name !in REPEATABLE) addMessage(Role.SYSTEM, "I did \"$name\" once. Repeating it wouldn't make sense.")

                    var i = 0
                    while (i < times) {
                        val r = withContext(Dispatchers.Default) { router.execute(a, userText, if (i == 0 && name !in SILENT) announcer else NO_ANNOUNCE) }
                        if (!r.ok) {
                            failed = true
                            addMessage(Role.SYSTEM, "⚠ ${r.message}")
                            tts.speak(listOf(Segment(Emotion.CONCERNED, "Sorry, ${r.message}")), flush = false)
                            break
                        }
                        if (i == 0) {
                            r.data?.let { data.append(name).append(": ").append(it).append('\n') }
                            done += a to r
                        }
                        i++
                        delay(if (times > 1) 450 else 150)
                    }
                }

                // After the actions: the model's own words, or a spoken status ("YouTube opened. What next?"),
                // then the microphone stays open for the next command (no wake word needed).
                if (parsed.actions.isNotEmpty() && speakNow) {
                    val allSilent = parsed.actions.all { it.str("a") in SILENT }
                    if (parsed.display.isNotBlank() && !allSilent) {
                        tts.speak(spokenSegments(parsed.segments, coding != null), flush = false, locale = engine.localeFor(parsed, lang))
                    } else if (!failed) {
                        feedbackFor(done, lang)?.let { tts.speak(listOf(Segment(Emotion.FRIENDLY, it)), flush = false, locale = lang.locale) }
                    }
                    if (!failed && done.isNotEmpty()) followUp()
                }

                if (!needsData || round >= 1 || data.isEmpty()) break
                history += Turn("user", "[system data, not from the user]\n$data", pendingShot)
                pendingShot = null
                round++
            }
        } catch (e: CancellationException) {
            addMessage(Role.SYSTEM, "Stopped")
            throw e
        } catch (e: ApiException) {
            setApi(if (e.kind == ApiException.Kind.NETWORK) ApiStatus.OFFLINE else ApiStatus.ERROR, friendly(e))
            scheduleRecheck()
            reply("[concerned] ${friendly(e)}", lang)
        } catch (e: Exception) {
            reply("[concerned] Something went wrong: ${e.message ?: "unknown error"}", lang)
        } finally {
            _state.update { it.copy(working = false) }
        }
    }

    /** What Marvis says after an action finished fine. */
    private fun feedbackFor(done: List<Pair<JSONObject, ActionResult>>, lang: Lang): String? {
        val (a, r) = done.lastOrNull() ?: return null
        val name = a.str("a")
        if (name in SILENT) return engine.stepText(Step.DONE_SILENT, settings.honorific.value, lang)
        return when (name) {
            "open_app" -> engine.stepText(Step.DONE_OPENED, r.message.removePrefix("Opened ").trim(), lang)
            "search_in_app" ->
                if (a.optBoolean("open_first")) engine.stepText(Step.DONE_GENERIC, "", lang)
                else engine.stepText(Step.DONE_SEARCH, a.str("query"), lang)
            "open_result", "whatsapp", "play_video" -> engine.stepText(Step.DONE_GENERIC, "", lang)
            else -> null
        }
    }

    /** Opens the mic for the next command without the wake word. Takes effect once Marvis has finished speaking. */
    private fun followUp() { VoiceBus.requests.tryEmit(Unit) }

    /** The newest [n] turns, starting at a real user turn (keeps simple questions fast). */
    private fun window(n: Int): List<Turn> {
        var from = (history.size - n).coerceAtLeast(0)
        while (from < history.size && (history[from].role != "user" || history[from].text.startsWith("[system data"))) from++
        return history.subList(from, history.size).toList()
    }

    // ---------------- autonomous research (background) ----------------

    /**
     * "Research <topic>": acknowledges at once, then works in the background (you can keep talking). When done it
     * speaks a summary, shows the full report in the captions, saves it in Memory and posts a notification.
     */
    private fun startResearch(original: String, topic: String, echo: Boolean = true) {
        val lang = engine.detect(original)
        if (echo) addMessage(Role.USER, original)
        val ack = engine.stepText(Step.RESEARCH_START, topic, lang)
        addMessage(Role.ASSISTANT, ack, Emotion.THOUGHTFUL)
        tts.speak(listOf(Segment(Emotion.THOUGHTFUL, ack)), flush = true, locale = lang.locale)

        val languageName = when (lang) {
            Lang.HI -> "Hindi (Devanagari script)"; Lang.HINGLISH -> "Hinglish (Hindi in Roman letters)"
            Lang.JA -> "Japanese"; Lang.KO -> "Korean"; Lang.ES -> "Spanish"; Lang.FR -> "French"; Lang.DE -> "German"
            else -> "English"
        }
        val wikiLang = when (lang) {
            Lang.HI -> "hi"; Lang.JA -> "ja"; Lang.KO -> "ko"; Lang.ES -> "es"; Lang.FR -> "fr"; Lang.DE -> "de"; else -> "en"
        }
        scope.launch {
            try {
                setActivity("research", "Researching: $topic")
                val report = research.run(topic, languageName, wikiLang) { msg -> addMessage(Role.SYSTEM, "Research: $msg") }
                memory.add("Research: ${report.topic}\n\n${report.summary}\n\n${report.body}")       // readable in Settings > Memory
                addMessage(Role.ASSISTANT, "${report.topic}\n\n${report.body}", Emotion.THOUGHTFUL)
                val spoken = ReplyParser.parse("[thoughtful] ${report.summary}")
                tts.speak(spoken.segments, flush = false, locale = lang.locale)
                notifyResearchReady(report.topic)
                followUp()
            } catch (e: CancellationException) {
                addMessage(Role.SYSTEM, "Research cancelled")
                throw e
            } catch (e: ApiException) {
                reply("[concerned] ${friendly(e)}", lang)
            } catch (e: Exception) {
                reply("[concerned] I couldn't finish the research: ${e.message ?: "unknown error"}.", lang)
            } finally {
                setActivity("research", null)
            }
        }
    }

    private fun notifyResearchReady(topic: String) {
        runCatching {
            val open = PendingIntent.getActivity(appCtx, 3, Intent(appCtx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(appCtx, MarvisApp.CHANNEL_REMINDERS)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Research ready")
                .setContentText(topic)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            appCtx.getSystemService(NotificationManager::class.java).notify(9100, n)
        }
    }

    // ---------------- instant silent commands ----------------

    /** Runs scroll / media / system actions with no AI call and no pre-speech, then says "Done sir, anything else?". */
    private suspend fun runQuick(actions: List<JSONObject>, repeat: Int, userText: String, lang: Lang, announce: Boolean = false) {
        val announcer: Announcer = { step, arg -> announce(engine.stepText(step, arg, lang), lang) }
        val done = ArrayList<Pair<JSONObject, ActionResult>>()
        var failed = false
        for (a in actions) {
            val name = a.str("a")
            val times = if (repeat > 1 && name in REPEATABLE) repeat else 1
            var i = 0
            while (i < times) {
                val r = withContext(Dispatchers.Default) { router.execute(a, userText, if (announce && i == 0) announcer else NO_ANNOUNCE) }
                if (!r.ok) {
                    failed = true
                    addMessage(Role.SYSTEM, "⚠ ${r.message}")
                    tts.speak(listOf(Segment(Emotion.CONCERNED, "Sorry, ${r.message}")), flush = true, locale = lang.locale)
                    break
                }
                if (i == 0) done += a to r
                i++
                delay(if (times > 1) 450 else 100)
            }
            if (failed) break
        }
        if (!failed) {
            feedbackFor(done, lang)?.let {
                addMessage(Role.ASSISTANT, it, Emotion.FRIENDLY)
                tts.speak(listOf(Segment(Emotion.FRIENDLY, it)), flush = true, locale = lang.locale)
            }
            followUp()
        }
    }

    // ---------------- 3D holograms ----------------

    /** "Analyze Mark 85 armor", "show the arc reactor": the hologram opens at once, the analysis fills in after. */
    private fun startHologram(original: String, subject: HoloSubject) {
        val lang = engine.detect(original)
        addMessage(Role.USER, original)
        if (!HologramBus.available.value) {
            reply("[concerned] Turn on the floating orb in Settings, with display over other apps allowed, and I'll project the hologram.", lang)
            return
        }
        HologramBus.events.tryEmit(HoloEvent.Show(subject))
        setActivity("holo", "Analysing ${subject.title}")
        scope.launch {
            try {
                val c = repo.ask(
                    system = "You write the readout for a holographic display. The subject is FICTION from films or a stylised model, so say " +
                        "\"in the films\" where relevant and never present it as real engineering. Reply in the user's language. " +
                        "Return ONLY JSON: {\"bullets\":[5 short facts, max 9 words each],\"spoken\":\"two plain sentences to read aloud\"}.",
                    user = "Subject: ${subject.title}", maxTokens = 450, effort = "low")
                val raw = c.text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                val j = JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1))
                val arr = j.optJSONArray("bullets")
                val bullets = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }
                HologramBus.events.tryEmit(HoloEvent.Details(bullets))
                val spoken = j.str("spoken")
                if (spoken.isNotBlank()) {
                    addMessage(Role.ASSISTANT, spoken, Emotion.THOUGHTFUL)
                    tts.speak(ReplyParser.parse("[thoughtful] $spoken").segments, flush = true, locale = lang.locale)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HologramBus.events.tryEmit(HoloEvent.Details(listOf("Analysis unavailable: ${e.message ?: "unknown error"}")))
            } finally {
                setActivity("holo", null)
            }
        }
    }

    // ---------------- "clean up background apps" ----------------

    private fun cleanFlow(original: String) {
        val lang = engine.detect(original)
        addMessage(Role.USER, original)
        scope.launch {
            mutex.withLock {
                speakAndWait(engine.stepText(Step.CLEANING, "", lang), lang)
                setActivity("clean", "Cleaning background apps")
                val r = try { cleaner.clean() } finally { setActivity("clean", null) }
                val text = if (lang == Lang.EN) "Done. ${r.summary()} What would you like next?" else engine.stepText(Step.DONE_GENERIC, "", lang)
                addMessage(Role.ASSISTANT, if (lang == Lang.EN) r.summary() else text, Emotion.FRIENDLY)
                tts.speak(listOf(Segment(Emotion.FRIENDLY, text)), flush = false, locale = lang.locale)
                followUp()
            }
        }
    }

    private fun collapseDuplicates(actions: List<JSONObject>): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (a in actions) if (out.isEmpty() || out.last().toString() != a.toString()) out += a
        return out
    }

    private suspend fun handleMemory(req: MemoryRequest, lang: Lang) {
        val payload = req.payload.ifBlank { lastExchange() }
        if (payload.isBlank()) {
            reply("[friendly] There's nothing to save yet. Tell me what to remember.", lang)
            return
        }
        when (memory.saveFromVoice(payload)) {
            SaveResult.OK -> {
                val msg = engine.phrase(Phrase.SAVED, lang)
                addMessage(Role.ASSISTANT, msg, Emotion.HAPPY)
                tts.speak(listOf(Segment(Emotion.HAPPY, msg)), flush = true, locale = lang.locale)
            }
            SaveResult.FULL -> reply("[concerned] My memory is full. Delete some notes in Settings.", lang)
            SaveResult.EMPTY -> reply("[friendly] I didn't catch what to save.", lang)
        }
    }

    private fun lastExchange(): String {
        val a = history.lastOrNull { it.role == "assistant" } ?: return ""
        val u = history.lastOrNull { it.role == "user" && !it.text.startsWith("[system data") }
        return buildString {
            u?.let { append("User asked: ").append(it.text).append('\n') }
            append("Marvis said: ").append(ReplyParser.parse(a.text).display)
        }
    }

    // ---------------- speech helpers ----------------

    /** Says a progress step WITHOUT waiting, so the action starts at once while the words play. */
    private fun announce(text: String, lang: Lang) {
        tts.speak(listOf(Segment(Emotion.CALM, text)), flush = true, locale = lang.locale)
    }

    /** Brackets would be read as emotion tags by the reply parser. */
    private fun safe(text: String) = text.replace('[', '(').replace(']', ')')

    private val codeFence = Regex("(?s)```.*?```|```.*$")

    /** Code is shown on screen and copied to the clipboard, never read aloud. */
    private fun spokenSegments(segs: List<Segment>, coding: Boolean): List<Segment> =
        if (!coding) segs
        else segs.map { it.copy(text = codeFence.replace(it.text, " ").replace(Regex("\\s+"), " ").trim()) }.filter { it.text.isNotBlank() }

    private fun copyCode(display: String) {
        val m = Regex("(?s)```[A-Za-z0-9+#._-]*\\n(.*?)```").find(display) ?: return
        val code = m.groupValues[1].trimEnd()
        if (code.isBlank()) return
        runCatching {
            appCtx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Marvis code", code))
            addMessage(Role.SYSTEM, "Code copied to the clipboard")
        }
    }

    private fun startSafely(i: Intent) {
        runCatching {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            (MarvisAccessibilityService.instance ?: appCtx).startActivity(i)
        }
    }

    // ---------------- live data and troubleshooting (free sources, no AI call) ----------------

    private suspend fun handleLive(intent: LiveIntent, lang: Lang) {
        _state.update { it.copy(working = true) }
        try {
            when (intent) {
                is LiveIntent.Weather -> {
                    var w: FreeApis.Weather? = null
                    if (intent.city.isBlank()) {
                        setActivity("live", "Finding where you are")
                        val here = locator.current()
                        if (here != null) {
                            RuntimeLog.add("location", "Location synced: ${here.label}")
                            w = free.weatherAt(here.lat, here.lon, here.label)
                        } else if (settings.homeCity.value.isNotBlank()) {
                            w = free.weather(settings.homeCity.value)
                        } else {
                            reply("[friendly] I need your location or a city. Say for example: weather in Delhi, or allow location when I ask.", lang)
                            return
                        }
                    } else {
                        setActivity("live", "Weather: ${intent.city}")
                        w = free.weather(intent.city)
                    }
                    if (w == null) reply("[concerned] I couldn't get the weather right now.", lang)
                    else {
                        val hiLo = if (w.max != null && w.min != null) " Today's high is ${w.max.roundToInt()} and the low is ${w.min.roundToInt()}." else ""
                        val rain = w.rain?.let { " There is a $it percent chance of rain." }.orEmpty()
                        val aq = free.airQuality(w.lat, w.lon)?.let { " Air quality is ${it.category}, AQI ${it.usAqi}." }.orEmpty()
                        reply("[friendly] In ${safe(w.place)} it is ${w.temp.roundToInt()} degrees with ${w.desc}, feels like ${w.feels.roundToInt()}.$hiLo$rain$aq", lang)
                    }
                }
                is LiveIntent.AirQuality -> {
                    val spot: Triple<Double, Double, String>? = if (intent.city.isBlank()) {
                        locator.current()?.also { RuntimeLog.add("location", "Location synced: ${it.label}") }?.let { Triple(it.lat, it.lon, it.label) }
                    } else free.nominatim(intent.city)?.let { Triple(it.lat, it.lon, it.name) }
                    if (spot == null) reply("[concerned] I couldn't work out where. Allow location, or say: air quality in Delhi.", lang)
                    else {
                        val aq = free.airQuality(spot.first, spot.second)
                        if (aq == null) reply("[concerned] I couldn't get the air quality right now.", lang)
                        else reply("[calm] Air quality in ${safe(spot.third)} is ${aq.category}, AQI ${aq.usAqi}" +
                            (aq.pm25?.let { ", fine particles ${it.roundToInt()} micrograms" } ?: "") + ".", lang)
                    }
                }
                is LiveIntent.WhereAmI -> {
                    val here = locator.current()
                    if (here == null) reply("[concerned] I can't see your location. Allow it when I ask, and try again.", lang)
                    else { RuntimeLog.add("location", "Location synced: ${here.label}"); reply("[calm] You're in ${safe(here.label)}.", lang) }
                }
                is LiveIntent.Define -> {
                    val d = free.define(intent.word)
                    if (d == null) reply("[concerned] I couldn't find ${safe(intent.word)} in the dictionary.", lang) else reply("[calm] ${safe(d)}", lang)
                }
                is LiveIntent.Navigate -> {
                    setActivity("live", "Finding ${intent.destination}")
                    val spot = free.nominatim(intent.destination)
                    val target = if (spot != null) "${spot.lat},${spot.lon}" else Uri.encode(intent.destination)
                    val maps = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$target")).setPackage("com.google.android.apps.maps")
                    val ok = Launcher.start(appCtx, maps) ||
                        Launcher.start(appCtx, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(intent.destination)}")))
                    RuntimeLog.add("maps", "Navigation started")
                    reply(if (ok) "[calm] Navigating to ${safe(spot?.name ?: intent.destination)}." else "[concerned] I couldn't open a maps app.", lang)
                }
                is LiveIntent.WebSearch -> {
                    setActivity("live", "Searching the web")
                    val found = free.tavily(intent.query)
                    if (found != null && (found.answer != null || found.hits.isNotEmpty())) {
                        addMessage(Role.ASSISTANT, listOfNotNull(found.answer) .plus(found.hits.map { "• ${it.title} (${it.url})" }).joinToString("\n"), Emotion.CALM)
                        reply("[calm] ${safe(found.answer ?: found.hits.first().snippet)}", lang)
                    } else {
                        val fallback = free.liveContext(intent.query)
                        if (fallback.isBlank()) reply("[concerned] I couldn't search the web right now.", lang)
                        else { addMessage(Role.ASSISTANT, fallback, Emotion.CALM); reply("[calm] ${safe(fallback.lines().first().take(280))}", lang) }
                    }
                }
                is LiveIntent.News -> {
                    setActivity("live", "Fetching news")
                    val heads = free.news(intent.query, 5)
                    if (heads.isEmpty()) reply("[concerned] I couldn't fetch the news right now.", lang)
                    else {
                        addMessage(Role.ASSISTANT, "News" + (if (intent.query.isNotBlank()) ": ${intent.query}" else "") + "\n" +
                            heads.joinToString("\n") { "• ${it.title}" + if (it.source.isNotBlank()) " (${it.source})" else "" }, Emotion.CALM)
                        tts.speak(listOf(Segment(Emotion.CALM, "Here are the top headlines. " + heads.take(3).joinToString(". ") { safe(it.title) })),
                            flush = false, locale = lang.locale)
                    }
                }
                is LiveIntent.Convert -> {
                    val r = free.rate(intent.from, intent.to)
                    if (r == null) reply("[concerned] I couldn't get the exchange rate right now.", lang)
                    else {
                        fun fmt(x: Double) = "%,.2f".format(Locale.US, x)
                        reply("[friendly] ${fmt(intent.amount)} ${intent.from} is about ${fmt(intent.amount * r)} ${intent.to}.", lang)
                    }
                }
                is LiveIntent.Crypto -> {
                    val p = free.crypto(intent.coinId)
                    if (p == null) reply("[concerned] I couldn't get the ${intent.label} price right now.", lang)
                    else {
                        fun fmt(x: Double) = "%,.2f".format(Locale.US, x)
                        val usd = p.first?.let { "${fmt(it)} US dollars" }
                        val inr = p.second?.let { "${fmt(it)} rupees" }
                        reply("[friendly] ${intent.label} is ${listOfNotNull(usd, inr).joinToString(", about ")}.", lang)
                    }
                }
                is LiveIntent.GitHub -> {
                    setActivity("live", "GitHub: ${intent.query}")
                    val repos = free.githubRepos(intent.query, 3)
                    if (repos.isEmpty()) {
                        reply("[concerned] GitHub returned nothing for ${safe(intent.query)}, or its free request limit is used up. A free GitHub token in Settings raises the limit.", lang)
                    } else {
                        addMessage(Role.ASSISTANT, "GitHub: ${intent.query}\n" + repos.joinToString("\n") {
                            "• ${it.name} (${it.stars} stars" + (if (it.language.isNotBlank()) ", ${it.language}" else "") + ") " + it.description }, Emotion.CALM)
                        tts.speak(listOf(Segment(Emotion.CALM, "Top results on GitHub: " +
                            repos.joinToString(". ") { "${safe(it.name.substringAfter('/'))} with ${it.stars} stars" })), flush = false, locale = lang.locale)
                    }
                }
                is LiveIntent.Diagnose -> {
                    setActivity("live", "Checking your phone")
                    val text = when (intent.kind) {
                        DiagKind.NETWORK -> diag.network()
                        DiagKind.STORAGE -> diag.storage()
                        DiagKind.MEMORY -> diag.memory()
                        DiagKind.BATTERY -> diag.battery()
                        DiagKind.ALL -> diag.all()
                    }
                    addMessage(Role.ASSISTANT, text, Emotion.CALM)
                    tts.speak(listOf(Segment(Emotion.CALM, safe(text.replace('\n', ' ')))), flush = false, locale = lang.locale)
                }
                is LiveIntent.Troubleshoot -> {
                    setActivity("live", "Troubleshooting")
                    val pkg = if (intent.app.isNotBlank()) router.packageFor(intent.app) else null
                    val r = trouble.run(intent.topic, intent.app, pkg)
                    addMessage(Role.ASSISTANT, r.steps, Emotion.CALM)
                    tts.speak(listOf(Segment(Emotion.CALM, safe(r.spoken))), flush = false, locale = lang.locale)
                    r.open?.let { startSafely(it) }
                }
            }
            followUp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reply("[concerned] That didn't work: ${e.message ?: "unknown error"}.", lang)
        } finally {
            setActivity("live", null)
            _state.update { it.copy(working = false) }
        }
    }

    // ---------------- agent features ----------------

    private suspend fun handleAgent(a: AgentIntent, lang: Lang): Boolean {
        _state.update { it.copy(working = true) }
        try {
            when (a) {
                is AgentIntent.Protocol -> {
                    setActivity("mode", a.mode.label)
                    val (said, open) = withContext(Dispatchers.Default) { protocols.apply(a.mode) }
                    reply("[calm] ${safe(said)}", lang)
                    open?.let { startSafely(it) }
                }
                is AgentIntent.Clipboard -> {
                    setActivity("skill", "Smart clipboard")
                    val r = skills.runClipboard(a.mode)
                    if (r.ok) addMessage(Role.ASSISTANT, r.output.take(1500), Emotion.CALM)
                    reply(if (r.ok) "[happy] ${r.spoken}" else "[concerned] ${safe(r.spoken)}", lang)
                }
                is AgentIntent.Vision -> handleVision(a.mode, lang)
                is AgentIntent.LearnStart -> {
                    if (MarvisAccessibilityService.instance == null) reply("[concerned] Turn on the Accessibility service first, then try again.", lang)
                    else {
                        WatchLearn.start(appCtx, a.name)
                        reply("[friendly] I'm watching. Do the steps now, then say stop learning.", lang)
                    }
                }
                AgentIntent.LearnStop -> {
                    val r = WatchLearn.stop(appCtx)
                    reply(if (r == null) "[concerned] I wasn't recording anything."
                          else "[happy] Saved ${safe(r.first)} with ${r.second} steps." + if (r.third) " I skipped the password fields." else "", lang)
                }
                AgentIntent.LearnList -> {
                    val names = WatchLearn.names(appCtx)
                    reply(if (names.isEmpty()) "[friendly] You haven't taught me any workflows yet. Say: learn this as, and a name."
                          else "[friendly] Your workflows: ${safe(names.joinToString(", "))}.", lang)
                }
                is AgentIntent.LearnDelete ->
                    reply(if (WatchLearn.delete(appCtx, a.name)) "[calm] Deleted ${safe(a.name)}." else "[concerned] I have no workflow called ${safe(a.name)}.", lang)
                is AgentIntent.Replay -> {
                    if (!WatchLearn.exists(appCtx, a.name)) {
                        if (a.explicit) reply("[concerned] I don't have a workflow called ${safe(a.name)}.", lang)
                        return a.explicit                              // "run <something else>" goes on to the normal pipeline
                    }
                    setActivity("learn", "Replaying ${a.name}")
                    announce("Running ${a.name}.", lang)
                    val why = WatchLearn.replay(appCtx, a.name)
                    reply(if (why.isEmpty()) "[happy] Done. Anything else?" else "[concerned] ${safe(why)}.", lang)
                }
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reply("[concerned] That didn't work: ${e.message ?: "unknown error"}.", lang)
            return true
        } finally {
            setActivity("mode", null); setActivity("skill", null); setActivity("learn", null)
            _state.update { it.copy(working = false) }
        }
    }

    /** Camera vision: ML Kit reads text on the phone (offline); a multimodal Brain model describes scenes when asked. */
    private suspend fun handleVision(mode: VisionMode, lang: Lang) {
        setActivity("vision", "Opening the camera")
        RuntimeLog.add("vision", "Camera capture requested")
        val shot = VisionBridge.capture(appCtx)
        if (shot == null) {
            reply("[concerned] I couldn't use the camera. Allow the camera permission when I ask, and try again.", lang)
            return
        }
        RuntimeLog.add("vision", "Photo taken, ${shot.text.length} characters of text found")
        val ocr = shot.text.replace(Regex("\\s+"), " ").trim()
        if (mode == VisionMode.OCR) {
            if (ocr.isBlank()) reply("[concerned] I couldn't find any text. Try more light and hold steadier.", lang)
            else {
                addMessage(Role.ASSISTANT, "Text I read:\n${shot.text.take(2000)}", Emotion.CALM)
                tts.speak(listOf(Segment(Emotion.CALM, safe(ocr.take(600)))), flush = false, locale = lang.locale)
            }
            return
        }
        if (settings.apiKey.value.isBlank() || shot.jpeg == null) {
            reply(if (ocr.isNotBlank()) "[calm] I can read text: ${safe(ocr.take(300))}" else "[concerned] I need a Brain AI key to describe pictures.", lang)
            return
        }
        try {
            val prompt = "Describe what the camera sees in two or three short sentences, for someone listening." +
                if (ocr.isNotBlank()) "\nText found on the image by on-device OCR: ${ocr.take(600)}" else ""
            val img = Base64.encodeToString(shot.jpeg, Base64.NO_WRAP)
            val c = repo.complete(listOf(Turn("user", prompt, img)), "You are Marvis, a voice assistant. Answer briefly and plainly.", 300, "low")
            reply("[calm] ${safe(c.text)}", lang)
        } catch (e: ApiException) {
            reply(if (ocr.isNotBlank()) "[calm] The AI couldn't describe it, but I can read: ${safe(ocr.take(300))}" else "[concerned] ${friendly(e)}", lang)
        }
    }

    private suspend fun handleInlineSkill(id: String, payload: String, lang: Lang) {
        _state.update { it.copy(working = true) }
        try {
            if (settings.apiKey.value.isBlank()) { reply("[concerned] I need a Brain AI key first. Hold the orb to add one.", lang); return }
            setActivity("skill", "Skill: $id")
            val input = if (id == "youtube-watch") (free.youtubeContext(payload) ?: "URL: $payload") else payload
            val out = skills.run(id, input)
            if (out == null) reply("[concerned] That skill isn't available in this build.", lang)
            else {
                addMessage(Role.ASSISTANT, out.take(1500), Emotion.CALM)
                if (id == "humanizer") writeClipboard(out)
                tts.speak(listOf(Segment(Emotion.CALM, safe(out.take(500)))), flush = false, locale = lang.locale)
            }
            followUp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            reply("[concerned] ${friendly(e)}", lang)
        } finally {
            setActivity("skill", null)
            _state.update { it.copy(working = false) }
        }
    }

    private fun writeClipboard(text: String) = com.marvis.ai.core.skills.ClipboardBridge.write(appCtx, text)

    // ---------------- password vault ----------------

    private val vault get() = (appCtx as MarvisApp).vault

    /** The vault gate: the secret code is asked EVERY time, with no grace period. With no code saved, the vault refuses. */
    private suspend fun vaultGate(lang: Lang): Boolean {
        if (!security.hasSecret.value) {
            reply("[concerned] Set your secret voice code in Settings, Security first. I won't fill or delete passwords without it.", lang)
            return false
        }
        return requireSecret(lang)
    }

    private suspend fun handleVault(cmd: VaultCmd, lang: Lang) {
        if (!vault.available) {
            reply("[concerned] Secure storage isn't available on this phone, so the vault is off.", lang)
            return
        }
        when (cmd) {
            is VaultCmd.ListAll -> {
                val l = vault.labels.value
                reply(if (l.isEmpty()) "[friendly] Your vault is empty." else "[friendly] You have saved logins for ${safe(l.joinToString(", "))}.", lang)
            }
            is VaultCmd.Save -> vaultSave(cmd.label, lang)
            is VaultCmd.Delete -> {
                val e = vault.get(cmd.label)
                if (e == null) { reply("[concerned] I have no saved login called ${safe(cmd.label)}.", lang); return }
                if (!vaultGate(lang)) return
                vault.delete(e.label)
                reply("[happy] Deleted the ${safe(e.label)} login.", lang)
            }
            is VaultCmd.Fill -> vaultFill(cmd.label, lang)
        }
    }

    /**
     * "Save password as Facebook password". Marvis reads the visible username from the login screen. Android hides
     * password text from other apps, so unless it is shown in clear text the password is typed in Marvis's own secure
     * screen: never spoken, never sent to a speech service or to the AI.
     */
    private suspend fun vaultSave(label: String, lang: Lang) {
        AppForeground.ensureBackground()
        delay(250)
        val form = withContext(Dispatchers.Default) { MarvisAccessibilityService.instance?.readLoginForm() }
        val rawPkg = form?.pkg ?: MarvisAccessibilityService.currentPackage.orEmpty()
        val pkg = if (rawPkg == appCtx.packageName) "" else rawPkg
        val host = form?.host.orEmpty()
        val user = form?.username.orEmpty()
        val pass = form?.passwordText.orEmpty()

        if (user.isNotEmpty() && pass.isNotEmpty()) {                         // both readable (password shown in clear text)
            val ok = vault.save(VaultEntry(label, user, pass, pkg, host))
            reply(if (ok) "[happy] Saved your ${safe(label)} login." else "[concerned] I couldn't save that login.", lang)
            return
        }
        val i = Intent(appCtx, VaultEntryActivity::class.java)
            .putExtra("label", label).putExtra("username", user).putExtra("password", pass)
            .putExtra("pkg", pkg).putExtra("host", host)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            (MarvisAccessibilityService.instance ?: appCtx).startActivity(i)
        } catch (e: Exception) {
            reply("[concerned] I couldn't open the secure screen. Add it in Settings, Password vault instead.", lang)
            return
        }
        val hint = if (user.isNotEmpty()) "I found the username. Type or paste the password on the secure screen."
                   else "Type the login details on the secure screen."
        reply("[friendly] $hint", lang)
    }

    /**
     * "Enter email and password of Facebook". The secret code is verified FIRST. Then the password is typed only into the
     * app (or website) it was saved from, so a look-alike screen in another app gets nothing.
     */
    private suspend fun vaultFill(label: String, lang: Lang) {
        val entry = vault.get(label)
        if (entry == null) {
            reply("[concerned] I don't have a saved login for ${safe(label)}. Open its login page and say: save password as ${safe(label)} password.", lang)
            return
        }
        if (!vaultGate(lang)) return                                          // nothing below runs without the right code
        val s = MarvisAccessibilityService.instance
        if (s == null) {
            reply("[concerned] Turn on the Accessibility service for Marvis so I can fill it in.", lang)
            return
        }
        AppForeground.ensureBackground()
        if (entry.pkg.isNotEmpty() && MarvisAccessibilityService.currentPackage != entry.pkg) {
            appCtx.packageManager.getLaunchIntentForPackage(entry.pkg)?.let { i ->
                startSafely(i)
                var waited = 0
                while (MarvisAccessibilityService.currentPackage != entry.pkg && waited < 4000) { delay(200); waited += 200 }
            }
        }
        delay(400)
        val cur = MarvisAccessibilityService.currentPackage.orEmpty()
        if (entry.pkg.isNotEmpty() && cur != entry.pkg) {
            reply("[concerned] The ${safe(entry.label)} app isn't on screen, so I won't type the password anywhere else.", lang)
            return
        }
        if (entry.host.isNotEmpty()) {
            val h = withContext(Dispatchers.Default) { s.currentHost() }
            val same = h != null && (h == entry.host || h.endsWith("." + entry.host) || entry.host.endsWith("." + h))
            if (!same) {
                reply("[concerned] This isn't ${safe(entry.host)}, so I won't fill the password here.", lang)
                return
            }
        }
        val r = withContext(Dispatchers.Default) { s.fillLogin(entry.username, entry.password) }
        if (r.ok && entry.pkg.isEmpty() && cur.isNotEmpty()) {               // first use: bind the login to this app from now on
            vault.save(entry.copy(pkg = cur, host = withContext(Dispatchers.Default) { s.currentHost().orEmpty() }))
        }
        reply(if (r.ok) "[happy] ${r.message}. Tap log in when you're ready." else "[concerned] Sorry, ${r.message}.", lang)
        if (r.ok) followUp()
    }

    /** Says a progress step aloud and waits until it has finished, so the action starts right after the words. */
    private suspend fun speakAndWait(text: String, lang: Lang) {
        tts.speak(listOf(Segment(Emotion.CALM, text)), flush = true, locale = lang.locale)
        withTimeoutOrNull(900) { state.first { it.speaking } }
        withTimeoutOrNull(6_000) { state.first { !it.speaking } }
    }

    private fun reply(raw: String, lang: Lang) {
        val p = ReplyParser.parse(raw)
        addMessage(Role.ASSISTANT, p.display, p.segments.firstOrNull()?.emotion)
        tts.speak(p.segments, flush = false, locale = lang.locale)
    }

    private fun addMessage(role: Role, text: String, emotion: Emotion? = null) =
        _state.update { it.copy(messages = (it.messages + ChatMessage(nextId++, role, text, emotion)).takeLast(60)) }

    private fun trimHistory() {
        while (history.size > 24) history.removeAt(0)
        while (history.isNotEmpty() && (history.first().role != "user" || history.first().text.startsWith("[system data"))) history.removeAt(0)
    }

    private fun friendly(e: ApiException): String {
        val who = settings.provider.value.label
        return when (e.kind) {
            ApiException.Kind.AUTH -> "$who rejected the API key. Hold the orb to check it."
            ApiException.Kind.CREDITS -> "$who says this model needs credits. I tried the backups too. Hold the orb to switch model or provider."
            ApiException.Kind.RATE_LIMIT -> "$who is rate-limiting me right now. I retried and rotated through the backup models. Wait a minute, or hold the orb to switch provider. Quick commands, weather, news and rates still work."
            ApiException.Kind.SERVER -> "$who is busy or overloaded. I retried and tried the backup models. Try again shortly."
            ApiException.Kind.MODEL -> "$who has no working model for me right now. Hold the orb to check the model name."
            ApiException.Kind.NETWORK -> if (e.message?.contains("No internet") == true) "I can't reach the internet right now." else "The connection to $who is unstable. Try again."
            ApiException.Kind.OTHER -> "The AI provider returned an error: ${e.message ?: "unknown error"}"
        }
    }
}
