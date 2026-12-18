package com.marvis.ai.ai

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.marvis.ai.core.network.ProviderId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** API key in EncryptedSharedPreferences; everything else in plain prefs. All exposed as StateFlows. */
class SettingsStore(ctx: Context) {
    companion object {
        const val DEFAULT_WAKE = "Marvis"
        val WAKE_PRESETS = listOf("Marvis", "Jarvis", "Friday")
        /** label to recognizer language tag ("auto" = device language + auto detection where supported). */
        val SPEECH_LANGS = listOf("Auto" to "auto", "English" to "en-IN", "हिन्दी" to "hi-IN", "日本語" to "ja-JP")
        private const val K_KEY = "openrouter_key"
        private const val K_ALWAYS = "always_on"
        private const val K_WAKE = "wake_name"
        private const val K_OVERLAY = "overlay_on"
        private const val K_LANG = "speech_lang"
        private const val K_REPEAT = "ask_repeat"
        private const val K_LOCKLISTEN = "lock_listen"
        private const val K_NEEDHEY = "wake_needs_hey"
        private const val K_LIVEBOX = "live_box"
        private const val K_CLOUDCMD = "cloud_commands"
        private const val K_SMARTMUTE = "smart_mute"
        private const val K_LISTENMEDIA = "listen_during_media"
        private const val K_HONORIFIC = "honorific"
        private const val K_SAYYES = "say_yes"
        private const val K_DEPTH = "voice_depth"
        private const val K_VOICE = "voice_name"
        private const val K_UNLOCKNOWAKE = "unlock_no_wake"
    }

    private val secure: SharedPreferences = try {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            ctx, "marvis_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    } catch (e: Exception) {
        ctx.getSharedPreferences("marvis_secure_fallback", Context.MODE_PRIVATE)
    }
    private val plain = ctx.getSharedPreferences("marvis_prefs", Context.MODE_PRIVATE)

    init {
        // v1.1 defaults: nothing may pause your media or ask before acting. Applied ONCE, so later choices are respected.
        if (!plain.getBoolean("defaults_v11", false)) {
            plain.edit().putBoolean(K_REPEAT, false).putBoolean("listen_during_media", false).putBoolean("defaults_v11", true).apply()
        }
    }

    // ---- Brain AI provider (OpenRouter, Gemini, Groq or custom). Each provider keeps its own key in the Keystore-backed store.
    private val _provider = MutableStateFlow(
        runCatching { ProviderId.valueOf(plain.getString("provider", ProviderId.OPENROUTER.name) ?: "") }.getOrDefault(ProviderId.OPENROUTER))
    val provider: StateFlow<ProviderId> = _provider.asStateFlow()

    private fun keyName(p: ProviderId) = if (p == ProviderId.OPENROUTER) K_KEY else "key_${p.name.lowercase()}"

    private val _apiKey = MutableStateFlow(secure.getString(keyName(_provider.value), "").orEmpty())
    /** The key of the ACTIVE provider. */
    val apiKey: StateFlow<String> = _apiKey.asStateFlow()
    fun keyFor(p: ProviderId): String = secure.getString(keyName(p), "").orEmpty()

    fun setProvider(p: ProviderId) {
        plain.edit().putString("provider", p.name).apply()
        _provider.value = p
        _apiKey.value = keyFor(p)
    }

    private val _customBase = MutableStateFlow(plain.getString("custom_base", "") ?: "")
    val customBaseUrl: StateFlow<String> = _customBase.asStateFlow()
    fun setCustomBaseUrl(v: String) { val x = v.trim().take(200); plain.edit().putString("custom_base", x).apply(); _customBase.value = x }

    private val _customModel = MutableStateFlow(plain.getString("custom_model", "") ?: "")
    val customModel: StateFlow<String> = _customModel.asStateFlow()
    fun setCustomModel(v: String) { val x = v.trim().take(120); plain.edit().putString("custom_model", x).apply(); _customModel.value = x }

    private val _onboarded = MutableStateFlow(plain.getBoolean("brain_onboarded", false))
    /** False until the user has chosen a Brain AI provider once (the first-run prompt). */
    val onboarded: StateFlow<Boolean> = _onboarded.asStateFlow()
    fun markOnboarded() { plain.edit().putBoolean("brain_onboarded", true).apply(); _onboarded.value = true }

    // ---- protocol modes: which app to bring forward
    private val focusFlows = listOf("study", "gaming", "night").associateWith { MutableStateFlow(plain.getString("focus_$it", "") ?: "") }
    fun focusApp(mode: String): StateFlow<String> = focusFlows.getValue(mode).asStateFlow()
    fun setFocusApp(mode: String, app: String) { val x = app.trim().take(60); plain.edit().putString("focus_$mode", x).apply(); focusFlows.getValue(mode).value = x }


    private val _alwaysOn = MutableStateFlow(plain.getBoolean(K_ALWAYS, false))
    val alwaysOn: StateFlow<Boolean> = _alwaysOn.asStateFlow()

    private val _wakeName = MutableStateFlow(
        plain.getString(K_WAKE, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_WAKE)
    val wakeName: StateFlow<String> = _wakeName.asStateFlow()

    private val _overlayOn = MutableStateFlow(plain.getBoolean(K_OVERLAY, true))
    val overlayOn: StateFlow<Boolean> = _overlayOn.asStateFlow()

    private val _speechLang = MutableStateFlow(plain.getString(K_LANG, "auto") ?: "auto")
    val speechLang: StateFlow<String> = _speechLang.asStateFlow()



    private val _askRepeat = MutableStateFlow(plain.getBoolean(K_REPEAT, false))
    val askRepeat: StateFlow<Boolean> = _askRepeat.asStateFlow()
    fun setAskRepeat(on: Boolean) { plain.edit().putBoolean(K_REPEAT, on).apply(); _askRepeat.value = on }

    private val _lockListen = MutableStateFlow(plain.getBoolean(K_LOCKLISTEN, true))
    /** Keep a CPU wake lock while listening so the wake word still works with the screen off or locked. */
    val lockScreenListening: StateFlow<Boolean> = _lockListen.asStateFlow()
    fun setLockScreenListening(on: Boolean) { plain.edit().putBoolean(K_LOCKLISTEN, on).apply(); _lockListen.value = on }

    private val _needHey = MutableStateFlow(plain.getBoolean(K_NEEDHEY, false))
    /** false (default): "Marvis" alone wakes it; "Hey Marvis" works too. true: a greeting is required. */
    val wakeNeedsHey: StateFlow<Boolean> = _needHey.asStateFlow()
    fun setWakeNeedsHey(on: Boolean) { plain.edit().putBoolean(K_NEEDHEY, on).apply(); _needHey.value = on }

    private val _unlockNoWake = MutableStateFlow(plain.getBoolean(K_UNLOCKNOWAKE, true))
    /** "Unlock my device" is accepted without the wake word (it only asks for the secret code, nothing else). */
    val unlockWithoutWake: StateFlow<Boolean> = _unlockNoWake.asStateFlow()
    fun setUnlockWithoutWake(on: Boolean) { plain.edit().putBoolean(K_UNLOCKNOWAKE, on).apply(); _unlockNoWake.value = on }

    private val _liveBox = MutableStateFlow(plain.getBoolean(K_LIVEBOX, true))
    /** Live "You / Marvis" text box under the floating orb. */
    val liveBox: StateFlow<Boolean> = _liveBox.asStateFlow()
    fun setLiveBox(on: Boolean) { plain.edit().putBoolean(K_LIVEBOX, on).apply(); _liveBox.value = on }

    private val _cloudCmd = MutableStateFlow(plain.getBoolean(K_CLOUDCMD, true))
    /** Commands (after the wake word) use the cloud speech service for better accuracy at a distance. Wake scanning stays on-device. */
    val cloudCommands: StateFlow<Boolean> = _cloudCmd.asStateFlow()
    fun setCloudCommands(on: Boolean) { plain.edit().putBoolean(K_CLOUDCMD, on).apply(); _cloudCmd.value = on }

    private val _depth = MutableStateFlow(plain.getFloat(K_DEPTH, 0.82f))
    /** 0.6 (deepest) .. 1.0 (natural): multiplies the voice pitch for a deeper male tone. */
    val voiceDepth: StateFlow<Float> = _depth.asStateFlow()
    fun setVoiceDepth(v: Float) { val x = v.coerceIn(0.6f, 1.0f); plain.edit().putFloat(K_DEPTH, x).apply(); _depth.value = x }

    private val _voiceName = MutableStateFlow(plain.getString(K_VOICE, "") ?: "")
    /** Empty = automatic (picks a male voice when one is installed). */
    val voiceName: StateFlow<String> = _voiceName.asStateFlow()
    fun setVoiceName(n: String) { plain.edit().putString(K_VOICE, n).apply(); _voiceName.value = n }


    private val _smartMute = MutableStateFlow(plain.getBoolean(K_SMARTMUTE, true))
    /** Fade media volume while Marvis talks, then rewind by the muted time. */
    val smartMute: StateFlow<Boolean> = _smartMute.asStateFlow()
    fun setSmartMute(on: Boolean) { plain.edit().putBoolean(K_SMARTMUTE, on).apply(); _smartMute.value = on }

    private val _honorific = MutableStateFlow(plain.getString(K_HONORIFIC, "sir") ?: "sir")
    /** How Marvis addresses you in "Done sir, anything else?". Blank = no title. */
    val honorific: StateFlow<String> = _honorific.asStateFlow()
    fun setHonorific(v: String) { val x = v.trim().take(20); plain.edit().putString(K_HONORIFIC, x).apply(); _honorific.value = x }

    private val _sayYes = MutableStateFlow(plain.getBoolean(K_SAYYES, false))
    /** false (default): a short chime answers the wake word, so you can speak at once with nothing clipped. */
    val sayYes: StateFlow<Boolean> = _sayYes.asStateFlow()
    fun setSayYes(on: Boolean) { plain.edit().putBoolean(K_SAYYES, on).apply(); _sayYes.value = on }

    private val _listenMedia = MutableStateFlow(plain.getBoolean(K_LISTENMEDIA, false))
    /** false (default): the wake-word mic stays closed while media plays, so listening can't pause or duck it. */
    val listenDuringMedia: StateFlow<Boolean> = _listenMedia.asStateFlow()
    fun setListenDuringMedia(on: Boolean) { plain.edit().putBoolean(K_LISTENMEDIA, on).apply(); _listenMedia.value = on }


    init {                                   // old builds stored a custom model and a YouTube key: gone for good
        secure.edit().remove("youtube_key").apply()
        plain.edit().remove("model").apply()
    }

    // ---- free-tier data sources (all optional; Marvis works without them) ----
    private val _newsProvider = MutableStateFlow(plain.getString("news_provider", "rss") ?: "rss")
    /** "rss" = Google News RSS, no key needed (default). "gnews" or "newsdata" = better results with a free key. */
    val newsProvider: StateFlow<String> = _newsProvider.asStateFlow()
    fun setNewsProvider(v: String) { plain.edit().putString("news_provider", v).apply(); _newsProvider.value = v }

    private val _newsKey = MutableStateFlow(secure.getString("news_key", "").orEmpty())
    val newsKey: StateFlow<String> = _newsKey.asStateFlow()
    fun saveNewsKey(k: String) { val v = k.trim(); secure.edit().putString("news_key", v).apply(); _newsKey.value = v }

    private val _githubToken = MutableStateFlow(secure.getString("github_token", "").orEmpty())
    /** Optional free GitHub token: raises the GitHub API limit from 60 to 5000 requests an hour. */
    val githubToken: StateFlow<String> = _githubToken.asStateFlow()
    fun saveGithubToken(k: String) { val v = k.trim(); secure.edit().putString("github_token", v).apply(); _githubToken.value = v }

    private val _homeCity = MutableStateFlow(plain.getString("home_city", "") ?: "")
    /** Used when you ask for the weather without naming a city. */
    val homeCity: StateFlow<String> = _homeCity.asStateFlow()
    fun setHomeCity(v: String) { val x = v.trim().take(60); plain.edit().putString("home_city", x).apply(); _homeCity.value = x }

    private val _farField = MutableStateFlow(plain.getBoolean("far_field", true))
    /** Android 13+: Marvis captures the mic itself (gain, noise suppression, echo cancel) and feeds the recognizer. */
    val farField: StateFlow<Boolean> = _farField.asStateFlow()
    fun setFarField(on: Boolean) { plain.edit().putBoolean("far_field", on).apply(); _farField.value = on }

    private val _offerSave = MutableStateFlow(plain.getBoolean("offer_save_login", true))
    /** When you tap a login button, Marvis offers to save the login (it never saves without you saying so). */
    val offerSaveLogin: StateFlow<Boolean> = _offerSave.asStateFlow()
    fun setOfferSaveLogin(on: Boolean) { plain.edit().putBoolean("offer_save_login", on).apply(); _offerSave.value = on }

    fun saveApiKey(k: String) {
        val v = k.trim()
        secure.edit().putString(keyName(_provider.value), v).apply()
        _apiKey.value = v
    }


    fun setAlwaysOn(on: Boolean) { plain.edit().putBoolean(K_ALWAYS, on).apply(); _alwaysOn.value = on }
    fun setOverlayOn(on: Boolean) { plain.edit().putBoolean(K_OVERLAY, on).apply(); _overlayOn.value = on }
    fun setSpeechLang(v: String) { plain.edit().putString(K_LANG, v).apply(); _speechLang.value = v }

    fun setWakeName(name: String) {
        val v = name.trim().replace(Regex("[^\\p{L} ]"), "").replace(Regex("\\s+"), " ").take(20).trim()
            .ifEmpty { DEFAULT_WAKE }
        plain.edit().putString(K_WAKE, v).apply()
        _wakeName.value = v
    }
}
