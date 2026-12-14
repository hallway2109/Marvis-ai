package com.marvis.ai.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.Surface
import com.marvis.ai.MarvisApp
import com.marvis.ai.MarvisRuntime
import com.marvis.ai.ai.Announcer
import com.marvis.ai.ai.NO_ANNOUNCE
import com.marvis.ai.ai.Step
import com.marvis.ai.ai.str
import com.marvis.ai.reminders.Repeat
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class ActionResult(val ok: Boolean, val message: String, val data: String? = null)

/**
 * Executes the [[do:{...}]] actions the model emits. Every step is announced aloud through [Announcer] first
 * ("Finding YouTube...", "Pausing media..."). Unlocking the phone is NOT an action: only the user's own spoken
 * command can start it.
 */
class ActionRouter(private val ctx: Context) {

    private fun good(msg: String = "done", data: String? = null) = ActionResult(true, msg, data)
    private fun fail(msg: String) = ActionResult(false, msg)
    private fun Boolean.res(yes: String, no: String) = if (this) good(yes) else fail(no)

    private val noA11y = "the Accessibility service is off; enable Marvis in Accessibility settings"
    private val media by lazy { MediaControl(ctx) }

    private fun desired(a: JSONObject): Boolean? = when (a.str("state")) {
        "on" -> true; "off" -> false; else -> null
    }

    /** Starts an activity; false when Android refused (no such app, blocked background start). Never throws. */
    private fun launch(i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (MarvisAccessibilityService.instance ?: ctx).startActivity(i)
        true
    } catch (e: Exception) { false }

    /** Package name of an installed app by its spoken name (null if none matches). */
    fun packageFor(name: String): String? = findApp(name)?.pkg

    private fun userSaidSend(userText: String) =
        Regex("\\bsend\\b|\\bbhej", RegexOption.IGNORE_CASE).containsMatchIn(userText)

    /** Will this action really send a message or email? (The brain asks for the secret code first.) */
    fun willSend(a: JSONObject, userText: String): Boolean =
        a.str("a") in setOf("sms", "email", "whatsapp") && a.optBoolean("send") && userSaidSend(userText)

    suspend fun execute(a: JSONObject, userText: String, announce: Announcer = NO_ANNOUNCE): ActionResult {
        val name = a.str("a")
        if (!MarvisRuntime.active) return fail("Marvis is stopped. Open the app to wake me up")
        when (name) {
            "reminder" -> return setReminder(a)
            "list_reminders" -> return listReminders()
            "cancel_reminder" -> { MarvisApp.instance.reminders.cancel(a.optLong("id")); return good("Reminder cancelled") }
            "media" -> return mediaCommand(a, announce)            // needs no accessibility, no need to leave Marvis
        }

        AppForeground.ensureBackground()                            // step aside so we act on the OTHER app
        val s = MarvisAccessibilityService.instance
        val needsA11y = setOf("scroll", "tap", "tap_text", "type", "system", "wifi", "bluetooth", "mobile_data",
            "read_screen", "search_in_app", "open_result", "whatsapp", "open_shorts")
        if (name in needsA11y && s == null) return fail(noA11y)
        val said = userSaidSend(userText)

        return when (name) {
            "open_app" -> openApp(a.str("name"), announce)
            "search_in_app" -> searchInApp(s!!, a.str("app"), a.str("query"), a.optBoolean("open_first"), announce)
            "open_result" -> {
                val n = a.optInt("n", 1).coerceAtLeast(1)
                announceOpening(announce, n)
                val onYoutube = MarvisAccessibilityService.currentPackage.orEmpty().contains("youtube", true)
                (if (onYoutube) s!!.openVideoResult(n) else s!!.openResult(n)).res("Opened result $n", "I couldn't find that result on screen")
            }
            "whatsapp" -> whatsapp(s!!, a, said, announce)
            "open_shorts" -> openShorts(s!!, a.str("app"))
            "play_video" -> playVideo(s, a.str("query"), a.str("channel"), a.optBoolean("latest"), announce)
            "close_app" -> closeApp(a.str("name"))
            "scroll" -> {
                val down = a.str("dir") != "up"
                announce(if (down) Step.SCROLL_DOWN else Step.SCROLL_UP, "")
                s!!.scroll(down).res("Scrolled", "couldn't scroll here")
            }
            "tap" -> { announce(Step.TAPPING, "the screen"); s!!.tap(a.optDouble("x").toFloat(), a.optDouble("y").toFloat()).res("Tapped", "tap failed") }
            "tap_text" -> { announce(Step.TAPPING, a.str("text")); s!!.clickByLabel(listOf(a.str("text"))).res("Clicked", "I couldn't find that on screen") }
            "type" -> {
                announce(Step.TYPING, "")
                s!!.typeText(a.str("text"), a.optBoolean("replace"), a.optBoolean("submit"))
                    .res("Typed", "there is no text field on screen to type into")
            }
            "system" -> { announce(Step.SYSTEM, a.str("action")); s!!.global(a.str("action")).res("Done", "that system action failed") }
            "read_screen" -> good("Screen read", s!!.dumpScreenText().ifBlank { "(no readable text on screen)" })
            "wifi" -> toggle(s!!, Intent(Settings.Panel.ACTION_WIFI), listOf("Wi-Fi", "Wi‑Fi", "Use Wi-Fi"), a, "Wi-Fi", announce)
            "bluetooth" -> toggle(s!!, Intent(Settings.ACTION_BLUETOOTH_SETTINGS), listOf("Use Bluetooth", "Bluetooth"), a, "Bluetooth", announce)
            "mobile_data" -> toggle(s!!, Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY), listOf("Mobile data", "Mobile network", "SIM"), a, "Mobile data", announce)
            "rotate" -> rotate(a.str("mode", "auto"))
            "email" -> { announce(Step.DRAFTING, "email"); email(a, said, announce) }
            "sms" -> { announce(Step.DRAFTING, "message"); sms(a, said, announce) }
            else -> fail("unknown action \"$name\"")
        }
    }

    // ---------------- media ----------------

    private suspend fun mediaCommand(a: JSONObject, announce: Announcer): ActionResult {
        val secs = a.optInt("seconds", 10).coerceIn(1, 600) * 1000L
        val cmd = a.str("cmd").lowercase()
        val (step, ok) = when (cmd) {
            "play", "resume" -> { announce(Step.MEDIA_PLAY, ""); Step.MEDIA_PLAY to media.play() }
            "pause", "stop" -> { announce(Step.MEDIA_PAUSE, ""); Step.MEDIA_PAUSE to media.pause() }
            "toggle" -> { announce(Step.MEDIA_PLAY, ""); Step.MEDIA_PLAY to media.toggle() }
            "rewind", "back" -> { announce(Step.MEDIA_REWIND, ""); Step.MEDIA_REWIND to media.seekBy(-secs) }
            "forward", "skip" -> { announce(Step.MEDIA_FORWARD, ""); Step.MEDIA_FORWARD to media.seekBy(secs) }
            "next" -> { announce(Step.MEDIA_NEXT, ""); Step.MEDIA_NEXT to media.next() }
            "previous" -> { announce(Step.MEDIA_PREVIOUS, ""); Step.MEDIA_PREVIOUS to media.previous() }
            else -> return fail("I don't know the media command \"$cmd\"")
        }
        return if (ok) good("Done ($step)") else fail("nothing is playing that I can control")
    }

    // ---------------- apps ----------------

    private suspend fun toggle(s: MarvisAccessibilityService, i: Intent, labels: List<String>, a: JSONObject, what: String, announce: Announcer): ActionResult {
        announce(Step.TOGGLING, what)
        val o = s.toggleSwitch(i, labels, desired(a))
        return if (o.ok) good("$what ${o.message}") else fail(o.message)
    }

    private data class AppMatch(val intent: Intent, val pkg: String, val label: String)

    private fun key(x: String) = x.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

    private val ALIASES = mapOf(
        "whatsup" to "whatsapp", "watsapp" to "whatsapp", "whatsap" to "whatsapp", "whatsappbusiness" to "whatsappbusiness",
        "insta" to "instagram", "fb" to "facebook", "yt" to "youtube", "ytmusic" to "youtubemusic", "gpay" to "googlepay",
        "playstore" to "playstore", "store" to "playstore", "setting" to "settings", "dialer" to "phone", "sms" to "messages",
        "mail" to "gmail", "browser" to "chrome", "maps" to "maps", "map" to "maps", "photos" to "photos", "gallery" to "gallery",
    )

    private fun distance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    /**
     * Spoken app name -> installed launcher app. Tolerant of speech errors: ignores spaces and punctuation ("you tube",
     * "what's app"), knows common nicknames, and accepts one or two wrong letters in longer names.
     */
    private fun findApp(query: String): AppMatch? {
        val cleaned = query.lowercase().replace(Regex("\\b(the|app|application|please)\\b"), " ")
        val q = key(cleaned).let { ALIASES[it] ?: it }
        if (q.isEmpty()) return null
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val labeled = apps.map { it to key(it.loadLabel(pm).toString()) }.filter { it.second.isNotEmpty() }
        val hit = labeled.firstOrNull { it.second == q }?.first
            ?: labeled.filter { it.second.startsWith(q) }.minByOrNull { it.second.length }?.first
            ?: labeled.filter { it.second.contains(q) }.minByOrNull { it.second.length }?.first
            ?: labeled.filter { q.length >= 5 && it.second.length >= 4 && q.contains(it.second) }.maxByOrNull { it.second.length }?.first
            ?: labeled.filter { q.length >= 5 && distance(it.second, q) <= (if (q.length >= 8) 2 else 1) }
                .minByOrNull { distance(it.second, q) }?.first
            ?: return null
        val pkg = hit.activityInfo.packageName
        val i = pm.getLaunchIntentForPackage(pkg) ?: return null
        return AppMatch(i, pkg, hit.loadLabel(pm).toString())
    }

    private suspend fun waitForApp(pkg: String, timeoutMs: Int = 7000) {
        if (MarvisAccessibilityService.instance == null) { delay(1200); return }      // can't see the screen: don't wait for nothing
        var waited = 0
        while (MarvisAccessibilityService.currentPackage != pkg && waited < timeoutMs) { delay(200); waited += 200 }
    }

    private suspend fun openApp(query: String, announce: Announcer): ActionResult {
        if (query.isBlank()) return fail("no app name given")
        val app = findApp(query) ?: return fail("I couldn't find an app called $query")
        announce(Step.OPENING_APP, app.label)
        val before = MarvisAccessibilityService.currentPackage
        if (!launch(app.intent)) return fail("Android wouldn't let me open ${app.label}")
        if (MarvisAccessibilityService.instance == null) { delay(800); return good("Opened ${app.label}") }
        var waited = 0
        while (MarvisAccessibilityService.currentPackage == before && before != app.pkg && waited < 3500) { delay(200); waited += 200 }
        return if (MarvisAccessibilityService.currentPackage == before && before != app.pkg) {
            fail("I tried to open ${app.label} but nothing came up. Android may be blocking it from the background")
        } else good("Opened ${app.label}")
    }

    /**
     * Closes an app the way Android allows: sends it Home if it is on screen, then ends its background processes.
     * (Apps running a foreground service, like a music player, can keep running. Android doesn't let any app force-stop another.)
     */
    private suspend fun closeApp(query: String): ActionResult {
        val q = query.trim().lowercase()
        val target: String
        val label: String
        if (q.isBlank() || q in setOf("this", "this app", "current", "current app", "it", "app")) {
            val cur = MarvisAccessibilityService.currentPackage ?: return fail("I can't tell which app is open")
            if (cur == ctx.packageName) return fail("That's me. Say \"quit Marvis\" from the orb menu to shut me down")
            target = cur
            label = runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(cur, 0)).toString() }.getOrDefault(cur)
        } else {
            val app = findApp(query) ?: return fail("I couldn't find an app called $query")
            if (app.pkg == ctx.packageName) return fail("That's me. Use the orb menu to quit Marvis")
            target = app.pkg
            label = app.label
        }
        val s = MarvisAccessibilityService.instance
        if (s != null && MarvisAccessibilityService.currentPackage == target) { s.global("home"); delay(450) }
        runCatching { ctx.getSystemService(android.app.ActivityManager::class.java)?.killBackgroundProcesses(target) }
        return good("Closed $label (sent home and ended its background processes)")
    }

    private suspend fun announceOpening(announce: Announcer, n: Int) {
        val pkg = MarvisAccessibilityService.currentPackage.orEmpty()
        if (pkg.contains("youtube", true)) announce(Step.OPENING_VIDEO, "") else announce(Step.OPENING_RESULT, n.toString())
    }

    /** Opens the app (if named), searches, and with [openFirst] also opens the first result ("play ..."). */
    private suspend fun searchInApp(s: MarvisAccessibilityService, appName: String, query: String, openFirst: Boolean, announce: Announcer): ActionResult {
        if (query.isBlank()) return fail("I didn't hear what to search for")
        var label = ""
        if (appName.isNotBlank()) {
            val app = findApp(appName) ?: return fail("I couldn't find an app called $appName")
            label = app.label
            announce(Step.FINDING_APP, app.label)
            if (app.pkg.contains("youtube")) {                         // reliable: open the results page, no typing
                announce(Step.SEARCHING, query)
                launch(Intent(Intent.ACTION_VIEW, Uri.parse(youtubeResultsUrl(query, false))).setPackage(app.pkg))
                waitForApp(app.pkg)
                if (!openFirst) { delay(1500); return good("Searched for \"$query\" in YouTube. The results are on screen; ask the user which one to open") }
                announceOpening(announce, 1)
                return if (openVideoWhenReady(s)) good("Searched for \"$query\" and opened the first video")
                else fail("I searched YouTube but couldn't open the first video")
            }
            launch(app.intent)
            waitForApp(app.pkg)
            delay(1200)
        }
        announce(Step.SEARCHING, query)
        val ok = s.searchInCurrentApp(query)
        val where = if (label.isNotBlank()) " in $label" else ""
        if (!ok) return fail("I couldn't find a search box$where")
        if (!openFirst) return good("Searched for \"$query\"$where. The results are on screen; ask the user which one to open")

        delay(1800)
        announceOpening(announce, 1)
        return if (s.openResult(1)) good("Searched for \"$query\"$where and opened the first result")
        else fail("I searched$where but couldn't open the first result")
    }

    // ---------------- video playback ----------------

    /**
     * Waits for the YouTube results to actually appear (up to 9 s, checking every 0.6 s) and taps the first real video
     * card. Strict checks never tap anything else while the page is still loading; one last relaxed try follows.
     */
    private suspend fun openVideoWhenReady(s: MarvisAccessibilityService, timeoutMs: Int = 9000): Boolean {
        delay(500)
        var waited = 0
        while (waited < timeoutMs) {
            if (s.openVideoResult(1, strict = true)) return true
            delay(600)
            waited += 600
        }
        return s.openVideoResult(1)
    }

    private fun youtubeResultsUrl(query: String, latest: Boolean): String =
        "https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8") +
            if (latest) "&sp=CAI%253D" else ""                         // CAI%3D = sort by upload date

    /**
     * Plays a video on YouTube, never with a blank or "null" query (no API key needed).
     *  1. Opens the results page for the query (sorted by upload date for "latest", with the channel name when given)
     *     and taps the first real video card.
     *  2. No query at all: taps the first video on the current YouTube screen (or opens YouTube first).
     */
    private suspend fun playVideo(
        s: MarvisAccessibilityService?, query: String, channel: String, latest: Boolean, announce: Announcer,
    ): ActionResult {
        val yt = findApp("YouTube") ?: return fail("YouTube isn't installed")
        val q = query.ifBlank { channel }

        if (q.isBlank()) {
            if (s == null) return fail(noA11y)
            if (MarvisAccessibilityService.currentPackage != yt.pkg) {
                announce(Step.FINDING_APP, yt.label)
                launch(yt.intent)
                waitForApp(yt.pkg)
                delay(1600)
            }
            announce(Step.OPENING_VIDEO, "")
            return if (s.openVideoResult(1)) good("Playing the first video on screen")
            else fail("I couldn't find a video to play on this screen")
        }

        announce(Step.FINDING_APP, yt.label)
        if (s == null) return fail(noA11y)
        announce(Step.SEARCHING, q)
        launch(Intent(Intent.ACTION_VIEW, Uri.parse(youtubeResultsUrl(q, latest))).setPackage(yt.pkg))
        waitForApp(yt.pkg)
        announce(Step.OPENING_VIDEO, "")
        return if (openVideoWhenReady(s)) good("Opened the ${if (latest) "newest" else "first"} video for \"$q\"")
        else fail("I opened YouTube for \"$q\" but couldn't start a video")
    }

    // ---------------- Shorts / Reels ----------------

    /**
     * Opens YouTube Shorts or Instagram Reels directly: launches the app, waits for it, presses the Shorts / Reels tab.
     * Silent on purpose: Marvis says "Done sir..." afterwards. If the tab can't be found on YouTube, the shorts link is tried.
     */
    private suspend fun openShorts(s: MarvisAccessibilityService, appName: String): ActionResult {
        val target = appName.ifBlank { "YouTube" }
        val app = findApp(target) ?: return fail("I couldn't find $target")
        launch(app.intent)
        waitForApp(app.pkg)
        delay(1300)
        val tab = when {
            app.pkg.contains("youtube") -> "Shorts"
            app.pkg.contains("instagram") || app.pkg.contains("facebook") -> "Reels"
            else -> return good("Opened ${app.label}")
        }
        var ok = s.clickByLabel(listOf(tab))
        if (!ok && app.pkg.contains("youtube")) {
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/shorts")).setPackage(app.pkg))
            delay(1500)
            ok = true
        }
        return if (ok) good("Opened $tab") else fail("I opened ${app.label} but couldn't find the $tab tab")
    }

    // ---------------- WhatsApp ----------------

    /** Opens WhatsApp, finds the chat (by number link, or by searching the contact), types the message, optionally sends. */
    private suspend fun whatsapp(s: MarvisAccessibilityService, a: JSONObject, said: Boolean, announce: Announcer): ActionResult {
        val app = findApp("WhatsApp") ?: return fail("WhatsApp isn't installed")
        val message = a.str("message")
        val contact = a.str("contact").trim()
        val number = a.str("number").filter { it.isDigit() }

        announce(Step.OPENING_APP, app.label)
        if (number.isNotEmpty()) {
            val link = "https://wa.me/$number" + if (message.isNotBlank()) "?text=" + Uri.encode(message) else ""
            launch(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(app.pkg))
            waitForApp(app.pkg)
            delay(1600)
        } else {
            launch(app.intent)
            waitForApp(app.pkg)
            delay(1500)
            if (contact.isBlank()) return good("WhatsApp is open")
            announce(Step.FINDING_CONTACT, contact)
            if (!s.searchInCurrentApp(contact)) return fail("I couldn't find WhatsApp's search")
            delay(1400)
            if (!s.clickRowWithText(contact)) return fail("I couldn't find $contact in WhatsApp")
            delay(1200)
            if (message.isNotBlank()) {
                announce(Step.TYPING_MESSAGE, "")
                if (!s.typeInMessageBox(message)) return fail("I couldn't find the message box")
            }
        }

        if (message.isBlank()) return good("The chat is open")
        if (!(a.optBoolean("send") && said)) return good("The message is typed in WhatsApp and not sent")
        announce(Step.SENDING, "")
        delay(500)
        return s.clickByLabel(listOf("Send")).res("Sent", "the message is typed but I couldn't find Send")
    }

    // ---------------- other actions ----------------

    private fun rotate(mode: String): ActionResult {
        if (!Settings.System.canWrite(ctx)) {
            launch(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            return fail("I need the 'Modify system settings' permission; I opened that page")
        }
        val cr = ctx.contentResolver
        if (mode == "auto") Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1)
        else {
            Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(cr, Settings.System.USER_ROTATION,
                if (mode == "landscape") Surface.ROTATION_90 else Surface.ROTATION_0)
        }
        return good("Orientation set to $mode")
    }

    private suspend fun email(a: JSONObject, said: Boolean, announce: Announcer): ActionResult {
        launch(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            .putExtra(Intent.EXTRA_EMAIL, arrayOf(a.str("to")))
            .putExtra(Intent.EXTRA_SUBJECT, a.str("subject"))
            .putExtra(Intent.EXTRA_TEXT, a.str("body")))
        return maybeSend(a.optBoolean("send") && said, "email draft", announce)
    }

    private suspend fun sms(a: JSONObject, said: Boolean, announce: Announcer): ActionResult {
        launch(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${a.str("number")}"))
            .putExtra("sms_body", a.str("message")))
        return maybeSend(a.optBoolean("send") && said, "message draft", announce)
    }

    private suspend fun maybeSend(send: Boolean, what: String, announce: Announcer): ActionResult {
        if (!send) return good("The $what is open and not sent")
        val s = MarvisAccessibilityService.instance ?: return good("The $what is open; enable accessibility so I can press Send")
        announce(Step.SENDING, "")
        delay(1800)
        return s.clickByLabel(listOf("Send", "Send message", "Send SMS")).res("Sent", "the $what is open but I couldn't find Send")
    }

    private suspend fun setReminder(a: JSONObject): ActionResult {
        val at = try { LocalDateTime.parse(a.str("when")) } catch (e: Exception) { return fail("I couldn't understand that time") }
        if (at.isBefore(LocalDateTime.now())) return fail("that time is already in the past")
        val r = MarvisApp.instance.reminders.create(
            a.str("title", "Reminder"), at, Repeat.from(a.str("repeat")), a.str("kind", "reminder"))
        return good("Saved #${r.id} for ${at.format(DateTimeFormatter.ofPattern("EEE d MMM, h:mm a"))}")
    }

    private suspend fun listReminders(): ActionResult {
        val items = MarvisApp.instance.reminders.list().joinToString("; ") {
            "#${it.id} ${it.title} at ${Instant.ofEpochMilli(it.triggerAt).atZone(ZoneId.systemDefault()).toLocalDateTime()} (${it.repeat})"
        }
        return good("Listed", items.ifEmpty { "No pending reminders" })
    }
}
