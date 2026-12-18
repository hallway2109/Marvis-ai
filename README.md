# Marvis 2.0: Android AI companion (OpenRouter)

## Package structure
```
app/src/main/java/com/marvis/ai/
├── MarvisApp.kt                 Application: Room DB, notification channel
├── MainActivity.kt              Permissions, MediaProjection consent, Compose host
├── ai/
│   ├── GeminiClient.kt          Multimodal REST client + function-calling loop
│   ├── MarvisTools.kt           Tool (function) declarations sent to Gemini
│   ├── SystemPrompt.kt          Persona, emotion tags, safety rules
│   └── Emotion.kt               warm/friendly/calm/enthusiastic -> TTS pitch/rate + orb colour
├── device/
│   ├── MarvisAccessibilityService.kt  scroll, tap, type, screenshot, settings-switch toggles, global buttons
│   ├── ActionRouter.kt          tool name -> device action (open app, rotate, email/SMS, reminders)
│   ├── ScreenCaptureHelper.kt   screenshot -> JPEG/base64 (a11y first, MediaProjection fallback)
│   ├── ScreenCaptureService.kt  foreground service holding MediaProjection
│   └── AppForeground.kt         lets Marvis step aside so tools act on the OTHER app
├── reminders/
│   ├── Reminder.kt              Room entity + DAO + database
│   ├── TaskReminderManager.kt   Room + AlarmManager scheduling, repeats
│   └── ReminderWorkers.kt       Receiver -> WorkManager worker -> notification; BootReceiver
├── voice/VoiceManagers.kt       SpeechRecognizer (STT) + emotion-tuned TextToSpeech
└── ui/                          MarvisViewModel, Theme, MarvisMainScreen (+ MarvisOrb)
```

## Setup
1. `cp local.properties.example local.properties`; set `sdk.dir` and `GEMINI_API_KEY` (https://aistudio.google.com).
2. Model ID lives in `app/build.gradle.kts` (`GEMINI_MODEL`). Newer Flash IDs (e.g. `gemini-3.8-flash`) are a one-line change.
3. Install, then:
   - Settings > Accessibility > Marvis > enable.
   - Android 13+ sideloaded apps: App info > ⋮ > **Allow restricted settings** first, or the accessibility toggle is greyed out.
   - Grant mic + notifications; for rotation allow "Modify system settings"; for exact reminders allow "Alarms & reminders".

## Build options
### A) Android Studio (most reliable)
Open the folder > Sync > Build > Build APK(s). Output: `app/build/outputs/apk/debug/app-debug.apk`.

### B) Command line (PC)
```
gradle wrapper --gradle-version 8.10.2     # once, generates ./gradlew
./gradlew :app:assembleDebug
```
Release: create a keystore (`keytool -genkeypair -v -keystore marvis.jks -alias marvis -keyalg RSA -keysize 2048 -validity 10000`), add a `signingConfig`, run `./gradlew :app:assembleRelease`.

### C) GitHub Actions (no local setup; best if you only have a phone)
Push this folder to a repo, add secret `GEMINI_API_KEY`, run the "Build Marvis APK" workflow, download the artifact.

### D) Termux (possible, but fiddly)
Google's SDK build tools are x86 binaries, so on ARM Termux you need community aarch64 builds. Needs ~6 GB+ free RAM.
```
pkg update && pkg install openjdk-17 gradle git wget unzip aapt2 -y
# 1. Get an aarch64 Android SDK (platform android-35 + build-tools 35.x), e.g. from the community
#    "android-sdk-tools" aarch64 releases for Termux; unpack to $HOME/android-sdk.
# 2. Point Gradle at it:
echo "sdk.dir=$HOME/android-sdk"  >> local.properties
echo "GEMINI_API_KEY=xxxx"        >> local.properties
echo "android.aapt2FromMavenOverride=$PREFIX/bin/aapt2" >> gradle.properties
echo "org.gradle.jvmargs=-Xmx2g"  >> gradle.properties
# 3. Build
gradle :app:assembleDebug --no-daemon
termux-open app/build/outputs/apk/debug/app-debug.apk
```
If this fails on AAPT2/KSP errors, use option C.

## Known platform limits (by design of Android, not bugs)
- **Wi-Fi / Bluetooth / mobile data**: no public API lets third-party apps flip these silently on Android 10+. Marvis opens the Settings page and presses the real switch via Accessibility. Labels vary by OEM; tune the label lists in `ActionRouter`.
- **Screenshots** of secure windows (banking, DRM video) are black.
- **Staying out of the way**: when Marvis is foreground it minimizes itself before acting. Next step for true Jarvis behaviour: a floating overlay bubble (`SYSTEM_ALERT_WINDOW`) or `VoiceInteractionService` so you can summon Marvis over any app.
- **API key in APK is extractable.** For anything you distribute, proxy requests through your own backend.
- Google Play restricts Accessibility apps to genuine accessibility use; plan for sideloading.


## v2 changes
- OpenRouter (`openrouter.ai/api/v1/chat/completions`). Key is entered in-app (status chip, top right), stored with EncryptedSharedPreferences. No key in the APK; the GitHub secret is no longer needed.
- 503/429 handling: 3 retries with backoff, then automatic fallback to `openrouter/free`.
- `MarvisVoiceService`: microphone foreground service, wake words "Hey Marvis" / "Marvis" / "Open Air" (edit `WAKE` regex).
- Emotion tags per sentence -> TTS pitch/rate + orb colour.
- Actions use a text protocol (`[[do:{...}]]`) so they work on free models that lack tool-calling.


## v4 (voice-first)
- No text input: orb + captions + 3 buttons (screen share, talk/stop, settings).
- Floating orb (`MarvisOverlayService`): tap = mic on/off with chime (tap while busy = stop), long-press = menu, drag = move.
- Wake word: Marvis / Jarvis / Friday / custom; recognised in Latin, Devanagari and katakana spellings.
- "I can't hear it, can you repeat that?" once when a command was expected but audio was unclear; then listening ends cleanly.
- "Let me think..." in the active language when processing starts.
- 50 MB Room memory (`MemoryManager`), editable in Settings; voice: "Remember this", "Ye memory me save karo".
- `onTaskRemoved` in voice, overlay, accessibility and capture services calls `MarvisRuntime.shutdown()`.

## v5: repeat guard
- Same task said more than once ("scroll down, scroll down, scroll down", or again within 60 s): Marvis asks "once or several times?", then "how many?", and does exactly that.
- Explicit counts ("3 times", "teen baar", "三回") skip the question. Max 10. Only scroll / tap / click / system buttons repeat; everything else runs once.
- Identical commands arriving while the first is still running are dropped. Toggle: Settings > Listening > "Ask before repeating a task".

## v6: automation, arc menu, security
- `search_in_app` + `open_result`: "Search cats in YouTube" opens the app, types and submits the query, then asks which result to open. "Open the first one", "scroll down", "scroll up" work by voice (smooth swipe gestures).
- Long-press the orb: rings pause and a circular arc menu opens around your finger. Drag along the arc to spin it; tap a bubble to choose, tap outside to close.
- Settings > Lock screen & Security: lock type (swipe / PIN / password / pattern grid), AI secret voice code, voice unlock switch, send-confirmation switch, screen-off listening.
- "Unlock my device": Marvis asks for the secret code. Right code = it enters the saved lock code through accessibility. Wrong code = "Denied request" and nothing happens. Only the user's spoken command can start an unlock (the AI can't).
- The spoken code is checked locally: hidden from live captions, never added to the chat or sent to the AI. 3 misses lock it for 5 minutes.

## v7: flexible wake word + direct secret code + sturdier unlock
- The name alone wakes Marvis ("Marvis", "Jarvis", "Friday" or a custom word); "Hey/Hi/Hello/OK" in front is optional. Settings > Wake word has "Require Hey" if a common word (Friday) triggers by mistake.
- "Unlock my device" works without the wake word (switch in Security). The next thing you say is taken whole as the secret code, no prefix. Wrong code = "Denied request".
- CPU + screen wake locks are held while the secret code is awaited so the phone can't sleep mid-speech.
- Unlock entry rebuilt: `UnlockActivity` asks Android to show the code entry, the service waits until the keypad / pattern pad / password box is really on screen, then types once. Added `flagIncludeNotImportantViews`, pattern dots read from the pad's own nodes, paste fallback for password boxes. Settings > Security > "Test unlock now".

## v1.0.1 additions
- Overlay: larger orb, live "YOU / MARVIS" box under it, mic button below. Settings > Floating orb > "Live text box".
- Spoken steps for every action (`Step` in AIIntelligenceEngine). The model's own words are spoken after the actions.
- `media` action (MediaControl + MarvisNotificationListener), `whatsapp` action, `search_in_app` with `open_first`.
- Voice service: fast wake on a lone name, command-time CPU + screen wake locks, recognizer rebuilt after repeated errors and every 10 minutes while idle.

## v1.0.1 (cinematic update)
- `hologram/`: Holo3D (meshes + projection, no 3D library), HologramView + HologramPanel (interactive HUD), HologramBus.
- `device/SmartAudio.kt`: fade media down while Marvis talks, restore, rewind by the muted time. Crash-safe volume restore.
- `AIIntelligenceEngine.quickActions`: instant, silent scroll / media / shorts / home / back commands (no AI call).
- Brain: SILENT actions are not announced, then "Done sir..." (`Step.DONE_SILENT`); `activity` flow drives the mini hologram.
- UI: `MarvisMainScreen` rewritten as a minimal HUD; floating orb is now a rotating mini hologram.

## Interaction fixes
- `ai/JsonExt.kt` (`JSONObject.str`): JSON null no longer becomes the text "null".
- `device/YouTubeLookup.kt` + `ActionRouter.playVideo`: exact video via API, or results page + `openVideoResult`.
- `MarvisVoiceService.mediaPoll`: media-aware listening (`VoiceMode.MEDIA`).
- `MarvisBrain`: `checkStatus/verifyConnection` (api states), `launchTurn` preemption (`currentTurn`), direct execution for quick actions.

## Free-only architecture (v1.0.1)
- `ai/OpenRouterRepository`: free router only; `freeCoder()` picks a $0 coding model live from OpenRouter's public model list.
- `live/LiveData.kt` (`FreeApis`): weather, news, Wikipedia, rates, GitHub. `ai/Intents.kt`: local voice-intent parsing (live data, vault, coding).
- `security/VaultStore` (EncryptedSharedPreferences), `ui/VaultEntryActivity` (FLAG_SECURE), `MarvisBrain.vaultFill` (secret code first).
- `voice/FarFieldMic` + `MarvisVoiceService.endBoostSession` (auto-fallback), `mediaPoll` (media-aware mic).
- `device/Diagnostics`, `device/Troubleshooter`.

## v1.1.0 architecture (Kotlin + C++ NDK)
- `app/src/main/cpp/`: `aes_gcm.cpp` (AES-256-GCM decrypt), `marvis_native.cpp` (JNI: key assembly, vault decrypt, audio DSP), `CMakeLists.txt`.
- `app/build.gradle.kts`: task `generateSkillVault` encrypts `app/skills-src/**` and the optional utility keys, and writes `vault_keys.h`.
- `core/security` (NativeVault, SkillVault, PermissionGate), `core/audio` (NativeDsp, SpeechLevel, FarFieldMic, VoiceLabels),
  `core/network` (BrainClient: providers, failover), `core/skills` (SkillEngine, ClipboardBridge), `core/automation` (WatchLearn,
  ProtocolModes, Vision, LocationHelper, PanicStop, AgentIntents), `core/watchdog`, `ui/orb` (GoldenOrb, OrbScreen, ControlSheet).
- Older packages (`ai`, `device`, `voice`, `ui`, `hologram`, `live`, `research`) are unchanged in place.

## Secrets
GitHub: repository Settings > Secrets and variables > Actions > New repository secret: `MARVIS_TAVILY_KEY`, `MARVIS_GITHUB_KEY` (both optional).
Skills: put your own `SKILL.md` and reference files in `app/skills-src/<skill-name>/`. They are encrypted at build time. Keep the repository private if they are proprietary.
