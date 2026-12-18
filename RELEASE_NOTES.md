# Marvis AI v1.1.0

## Fixed
- **Invisible dark-mode text.** Root cause: Compose's default text colour is black unless something supplies a content colour. The theme now wraps the app in a Surface that does, so even a bare `Text()` is light on the OLED background. Palette is exactly background #05070A, surface #0D1015, text #F2F2F2 / #E6E6E6 / #A0A0A0, accent #FFB300.
- **AI failover.** Exponential backoff on 429 / 5xx / timeouts, rotation through backup models, live model discovery when a model name is retired (404), a 22 s ceiling, Retry-After respected. Works with OpenRouter, Gemini, Groq or a custom OpenAI-compatible endpoint.
- **Defaults.** "Keep listening while media plays" and "Ask before repeating a task" are OFF (applied once, later choices are kept).
- **Navigation-bar clipping.** `navigationBarsPadding()` plus a 28 dp spacer on the home screen, both sheets and settings.
- **Voice names.** `en-in-x-ena-network` becomes "English (India) · Voice 1 · Online".

## New
- **Golden orb home screen** (native Canvas): wireframe sphere, orbital arcs, glowing core, 65 drifting particles, voice-synced breathing, 1.2 s boot sequence, spoken "Welcome back", waveform, live runtime log. Hold the orb for about 1.5 s for the control panel (Brain AI provider, wake word, voice, permission switches).
- **C++ NDK core:** AES-256-GCM vault decryption with the key rebuilt from four shares in RAM, plus the audio DSP (RMS and the far-field gain stage).
- **Encrypted skills:** a Gradle task encrypts `app/skills-src/` at build time; only the native library decrypts, in RAM; buffers are wiped after the request. One skill is loaded per request.
- **Watch & Learn:** record UI steps by voice name (Room database), replay on command. Passwords are never recorded.
- **Protocol modes:** study, gaming, night protocol, normal.
- **Smart clipboard:** read, route, run, write back, without opening the app.
- **Camera vision:** CameraX plus ML Kit offline OCR, plus multimodal description. Permission asked only when used.
- **Live location:** approximate location, only when a command needs it.
- **Keyless utilities:** Open-Meteo weather and air quality, Jina Reader, Nominatim plus Google Maps intents, Google News RSS, Wikipedia, CoinGecko, Frankfurter, dictionaryapi.dev, GitHub. Optional Tavily web search and GitHub token from the vault.
- **Watchdog:** event-based health checks plus WorkManager; **panic stop:** Volume Up + Down.

## Build secrets
Never commit keys. Add `MARVIS_TAVILY_KEY` and `MARVIS_GITHUB_KEY` as GitHub Actions secrets (or in a local, git-ignored `local.properties`). They are encrypted into the vault during the build.

## Known limits
- Encryption protects against unzipping the APK, not against a determined attacker with a debugger: anything the app can decrypt, they can too. A bundled key is shared by every user.
- Android does not let an app re-enable its own accessibility service or start the microphone service from the background (Android 14+). The watchdog tells you instead.
- Camera OCR reads Latin script by default.
