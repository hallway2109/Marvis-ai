# Marvis AI v1.0.1

## This update
**Automation**: open, close, type, scroll, toggles and video search/play run instantly, without an AI call. App names are matched tolerantly ("you tube", "what's app"), opens are verified, typing appends to the field and falls back to paste, YouTube results are waited for instead of tapped too early, and the "null" bug (JSON null read as the text "null") is fixed.
**No thinking mode**: the thinking state, the "Let me think" cue and its setting are gone; replies are short and immediate.
**Pure dark UI**: OLED black, charcoal surfaces, cyan glow, always dark, dark system bars, responsive layout, black floating HUD.
**Voice**: far-field mic pipeline (Android 13+: hardware noise suppression, echo cancel, auto gain plus software gain, with automatic fallback), media-aware listening so the mic never pauses your video, tap to talk over media.
**Free-only AI**: locked to OpenRouter's free tier (the openrouter/free router; free coding models found live). No model picker, no YouTube key, no paid web search. Free accounts allow about 50 AI requests a day, so most commands never use the AI.
**Free data (no key)**: weather (Open-Meteo), news (Google News RSS), Wikipedia, exchange rates (open.er-api.com), crypto (CoinGecko), GitHub search. Optional free keys: GNews or NewsData.io, GitHub token.
**Code help**: write, review and debug with a free coding model. Code is shown and copied to the clipboard, never read aloud; "debug what's on my screen" reads the screen text.
**Troubleshooting**: Facebook recovery guidance (official pages only), app crashes, network, storage, slow phone, plus battery/RAM checks.
**Password vault**: encrypted (Android Keystore), saved by voice, filled only after the secret code, only into the app or website it came from.
**Kill switch**: a new command or "stop" cancels the running AI call, speech and steps at once.

## Known limits
- The AI is free-tier: about 50 requests a day, 20 a minute. Failed attempts count, so Marvis does not retry blindly.
- Android hides password text from other apps, so passwords are typed once on Marvis's own secure screen.
- X/Twitter's free API cannot read posts, so it is not used.
- Closing an app sends it home and ends its background processes; apps with a foreground service can keep running.
- Far-field boost needs Android 13+ and a speech service that accepts external audio; otherwise Marvis falls back by itself.
