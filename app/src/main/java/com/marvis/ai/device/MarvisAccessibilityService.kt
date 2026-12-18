package com.marvis.ai.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import com.marvis.ai.security.LockType
import android.os.PersistableBundle
import android.os.Build
import android.content.ClipboardManager
import android.content.ClipDescription
import android.content.ClipData
import android.graphics.PointF
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.marvis.ai.MarvisApp
import com.marvis.ai.MarvisRuntime
import com.marvis.ai.core.automation.PanicStop
import com.marvis.ai.core.automation.WatchLearn
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

data class Outcome(val ok: Boolean, val message: String)

/**
 * The "hands" of Marvis. Everything here runs through the user-granted Accessibility permission.
 * Note: Android does not let ANY third-party app flip Wi-Fi/Bluetooth/mobile-data APIs directly on modern versions,
 * so toggles open the relevant Settings panel and click the real switch, like a human would.
 */
class MarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: MarvisAccessibilityService? = null
        /** Package of the app currently on screen (ignores SystemUI), used as context for the AI. */
        @Volatile var currentPackage: String? = null
        val isRunning get() = instance != null
    }

    override fun onServiceConnected() { instance = this }
    /** Background work for event handlers: node scanning never runs on the main thread. */
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        com.marvis.ai.core.watchdog.Watchdog.checkSoon(applicationContext)      // event: we just lost the service
        return super.onUnbind(intent)
    }

    override fun onDestroy() { bgScope.cancel(); super.onDestroy() }

    /** Volume Up + Volume Down together = panic stop. Never consumes a key. */
    override fun onKeyEvent(event: KeyEvent): Boolean = PanicStop.onKey(event)
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (pkg != null && !pkg.startsWith("com.android.systemui")) currentPackage = pkg
        }
        if (event != null && WatchLearn.recording) WatchLearn.capture(event)       // copies a few fields; the work is on Dispatchers.Default
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) maybeOfferSave(event)
    }

    private var lastOfferPkg = ""
    private var lastOfferAt = 0L

    /**
     * Auto-detect a login: you tap "Log in" while a password box holds text. Marvis then OFFERS to keep it ("say: save
     * password as ..."). It saves nothing by itself, reads no password (Android hides those from accessibility) and
     * only looks at the screen for that one tap.
     */
    private fun maybeOfferSave(event: AccessibilityEvent) {
        try {
            val app = MarvisApp.instance
            if (!MarvisRuntime.active || !app.settings.offerSaveLogin.value || !app.vault.available) return
            val pkg = event.packageName?.toString() ?: return
            if (pkg == packageName || pkg.startsWith("com.android.systemui")) return
            val label = (event.text.joinToString(" ") + " " + (event.contentDescription ?: "")).lowercase()
            if (!Regex("\\b(log ?in|sign ?in|login)\\b").containsMatchIn(label)) return
            val now = System.currentTimeMillis()
            if (pkg == lastOfferPkg && now - lastOfferAt < 10 * 60_000L) return
            if (app.vault.hasPackage(pkg)) return
            lastOfferPkg = pkg; lastOfferAt = now
            bgScope.launch {                                              // the node walk happens off the main thread
                val form = readLoginForm() ?: return@launch
                if (!form.passwordPresent || !form.passwordFilled) { lastOfferAt = 0L; return@launch }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                app.brain.note("Login detected. Say \"save password as\" and a name (for example \"save password as Facebook password\") to keep it in the vault.")
                app.brain.say("I noticed a login. Say save password as, and a name, if you want me to keep it.")
                }
            }
        } catch (e: Exception) { /* never break the host app over this */ }
    }
    override fun onInterrupt() = Unit

    /** App swiped from Recents: stop everything and refuse further actions until the app is opened again. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        com.marvis.ai.MarvisRuntime.shutdown(this)
        super.onTaskRemoved(rootIntent)
    }

    // ---------- Global buttons ----------
    fun global(action: String): Boolean = when (action) {
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "lock_screen" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        "screenshot" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        else -> false
    }

    // ---------- Scroll / tap / type ----------
    /** Smooth finger swipe first (works in every app); falls back to the node's scroll action. */
    suspend fun scroll(down: Boolean): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val (from, to) = if (down) dm.heightPixels * 0.68f to dm.heightPixels * 0.30f
                         else dm.heightPixels * 0.30f to dm.heightPixels * 0.68f
        if (gesture(Path().apply { moveTo(x, from); lineTo(x, to) }, 480)) return true
        val target = rootInActiveWindow?.let { findFirst(it) { n -> n.isScrollable } }
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return target?.performAction(action) == true
    }

    suspend fun tap(x: Float, y: Float) = gesture(Path().apply { moveTo(x, y) }, 60)

    private suspend fun gesture(path: Path, durationMs: Long): Boolean = suspendCancellableCoroutine { cont ->
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val dispatched = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!dispatched && cont.isActive) cont.resume(false)
    }

    fun clickByLabel(labels: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        for (label in labels) {
            val nodes = root.findAccessibilityNodeInfosByText(label)
            val ordered = nodes.sortedByDescending {
                it.text?.toString().equals(label, true) || it.contentDescription?.toString().equals(label, true)
            }
            for (n in ordered) if (clickNode(n)) return true
        }
        return false
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent; hops++
        }
        return false
    }

    /**
     * Types into the focused field (or the first visible one), APPENDING to what is already there unless [replace].
     * Falls back to a clipboard paste when the app refuses direct text setting. [submit] presses the keyboard's Enter.
     */
    suspend fun typeText(text: String, replace: Boolean = false, submit: Boolean = false): Boolean {
        if (text.isEmpty()) return false
        val root = rootInActiveWindow ?: return false
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirst(root) { it.isEditable && it.isVisibleToUser && !it.isPassword }
            ?: return false
        if (!field.isFocused) {
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(150)
        }
        val existing = if (replace || field.isShowingHintText) "" else field.text?.toString().orEmpty()
        val joined = if (existing.isEmpty()) text else existing + (if (existing.endsWith(" ")) "" else " ") + text
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, joined) }
        var ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) ok = pasteInto(field, text)
        if (ok && submit) {
            delay(200)
            field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    // ---------- Watch & Learn replay ----------

    /** Finds the recorded target (id, then text, then description, then screen position) and performs one step. */
    suspend fun performReplayStep(kind: String, viewId: String, text: String, desc: String, bounds: IntArray, input: String): Boolean {
        if (kind == "scroll_fwd") return scroll(true)
        if (kind == "scroll_back") return scroll(false)
        val root = rootInActiveWindow ?: return false
        val node = (if (viewId.isNotEmpty()) findFirst(root) { idName(it) == viewId && it.isVisibleToUser } else null)
            ?: (if (text.isNotEmpty()) findFirst(root) { it.isVisibleToUser && it.text?.toString() == text } else null)
            ?: (if (desc.isNotEmpty()) findFirst(root) { it.isVisibleToUser && it.contentDescription?.toString() == desc } else null)
        return when (kind) {
            "click" -> when {
                node != null -> clickNode(node) || tap(Rect().also { node.getBoundsInScreen(it) }.exactCenterX(), Rect().also { node.getBoundsInScreen(it) }.exactCenterY())
                bounds.size == 4 && bounds[2] > bounds[0] && bounds[3] > bounds[1] -> tap((bounds[0] + bounds[2]) / 2f, (bounds[1] + bounds[3]) / 2f)
                else -> false
            }
            "text" -> if (node != null && !node.isPassword) setFieldText(node, input) else false
            else -> false
        }
    }

    // ---------- Login forms (password vault) ----------

    data class LoginForm(
        val username: String?, val passwordPresent: Boolean, val passwordFilled: Boolean,
        val passwordText: String?, val pkg: String, val host: String,
    )

    private fun fieldText(n: AccessibilityNodeInfo): String = if (n.isShowingHintText) "" else n.text?.toString().orEmpty()

    private fun visibleEdits(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        collect(root, { it.isEditable && it.isVisibleToUser }, out)
        return out
    }

    private fun top(n: AccessibilityNodeInfo): Int = Rect().also { n.getBoundsInScreen(it) }.top

    private fun usernameFieldFor(edits: List<AccessibilityNodeInfo>, pass: AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        if (pass == null) edits.firstOrNull { !it.isPassword }
        else edits.filter { !it.isPassword && top(it) <= top(pass) }.lastOrNull()

    /**
     * What is on screen: the username (if readable), whether a password box exists and has text, and the password ONLY if
     * it is real text. Android masks password boxes for accessibility services (dots), so normally it is null.
     */
    fun readLoginForm(): LoginForm? {
        val root = rootInActiveWindow ?: return null
        val edits = visibleEdits(root)
        val pass = edits.firstOrNull { it.isPassword }
        val user = usernameFieldFor(edits, pass)
        val pt = pass?.let { fieldText(it) }.orEmpty()
        val real = pt.isNotEmpty() && !Regex("^[\u2022\u25CF\u00B7\u2219*\\s]+$").matches(pt)
        return LoginForm(
            username = user?.let { fieldText(it) }?.takeIf { it.isNotBlank() },
            passwordPresent = pass != null, passwordFilled = pt.isNotEmpty(),
            passwordText = if (real) pt else null,
            pkg = currentPackage.orEmpty(), host = currentHost().orEmpty(),
        )
    }

    /** Website of the current browser tab (from the address bar), or null when this isn't a readable browser. */
    fun currentHost(): String? {
        val root = rootInActiveWindow ?: return null
        val bar = findFirst(root) { n ->
            val id = idName(n)
            n.isVisibleToUser && (id.contains("url_bar") || id.contains("location_bar_edit") || id.contains("toolbar_url") || id.contains("url_view"))
        } ?: return null
        val raw = bar.text?.toString()?.trim().orEmpty().lowercase()
        if (raw.isEmpty()) return null
        return raw.removePrefix("https://").removePrefix("http://").removePrefix("www.").substringBefore('/').substringBefore('?')
            .takeIf { it.isNotBlank() }
    }

    /** Types the saved username and password into the visible login form. Returns what was filled. */
    suspend fun fillLogin(user: String, pass: String): Outcome {
        val root = rootInActiveWindow ?: return Outcome(false, "I can't read this screen")
        val edits = visibleEdits(root)
        val passField = edits.firstOrNull { it.isPassword }
        val userField = usernameFieldFor(edits, passField)
        if (userField == null && passField == null) return Outcome(false, "I don't see a login form on this screen")
        val filled = ArrayList<String>()
        if (userField != null && user.isNotEmpty() && setFieldText(userField, user)) filled += "the email or username"
        if (passField != null && setFieldText(passField, pass)) filled += "the password"
        return if (filled.isEmpty()) Outcome(false, "the app wouldn't let me type there")
        else Outcome(true, "Filled " + filled.joinToString(" and "))
    }

    private suspend fun setFieldText(f: AccessibilityNodeInfo, text: String): Boolean {
        f.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) || pasteInto(f, text)
    }

    // ---------- Reading the screen ----------
    fun dumpScreenText(limit: Int = 6000): String {
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || sb.length > limit) return
            if (n.isVisibleToUser) {
                val t = n.text?.toString() ?: n.contentDescription?.toString()
                if (!t.isNullOrBlank()) sb.append(t.trim()).append('\n')
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(rootInActiveWindow)
        return sb.toString().take(limit)
    }

    /** Full-screen screenshot (API 30+). Black for FLAG_SECURE windows (banking apps, etc.). */
    suspend fun screenshot(): Bitmap? = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val hb = result.hardwareBuffer
                val bmp = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                hb.close()
                if (cont.isActive) cont.resume(bmp)
            }
            override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
        })
    }


    // ---------- In-app search and results ----------

    private fun findSearchField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.let { r -> findFirst(r) { it.isEditable && it.isVisibleToUser } }

    /** Types [query] into the current app's search box (opening the search UI first if needed) and submits it. */
    suspend fun searchInCurrentApp(query: String): Boolean {
        var field = findSearchField()
        if (field == null) {
            clickByLabel(listOf("Search", "Search or type URL", "Find", "Search YouTube", "Search Google"))
            delay(900)
            field = findSearchField()
        }
        if (field == null) return false
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
        }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        delay(600)
        val fresh = findSearchField() ?: field
        val submitted = fresh.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        if (!submitted) clickByLabel(listOf("Search", "Go"))
        delay(800)
        return true
    }

    /** Opens the n-th visible result (1 = first): large clickable rows below the app bar, top to bottom. */
    suspend fun openResult(n: Int): Boolean {
        val root = rootInActiveWindow ?: return false
        val dm = resources.displayMetrics
        val minTop = dm.heightPixels * 0.13f
        val maxBottom = dm.heightPixels * 0.95f
        val rows = ArrayList<Pair<Rect, AccessibilityNodeInfo>>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser && node.isClickable) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top >= minTop && r.bottom <= maxBottom &&
                    r.height() >= dm.heightPixels * 0.07f && r.width() >= dm.widthPixels * 0.45f) rows += r to node
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        val sorted = rows.sortedBy { it.first.top }
        val distinct = ArrayList<Pair<Rect, AccessibilityNodeInfo>>()
        for (row in sorted) {
            if (distinct.isEmpty() || row.first.top - distinct.last().first.top > dm.heightPixels * 0.04f) distinct += row
        }
        val pick = distinct.getOrNull(n - 1) ?: return false
        if (pick.second.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return tap(pick.first.exactCenterX(), pick.first.exactCenterY())
    }

    // ---------- Lock screen ----------

    private fun lockRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        for (w in windows) w.root?.let { roots += it }
        rootInActiveWindow?.let { roots += it }
        return roots
    }

    private fun idName(n: AccessibilityNodeInfo): String = n.viewIdResourceName.orEmpty()

    suspend fun swipeUpFromBottom(): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        return gesture(Path().apply { moveTo(x, dm.heightPixels * 0.92f); lineTo(x, dm.heightPixels * 0.35f) }, 380)
    }

    private suspend fun waitFor(timeoutMs: Long, ready: () -> Boolean): Boolean {
        var waited = 0L
        while (waited < timeoutMs) {
            if (ready()) return true
            delay(250)
            waited += 250
        }
        return ready()
    }

    /** One short summary used in error messages: tells apart "screen hidden" from "keys not recognised". */
    fun describeLockScreen(): String {
        var nodes = 0
        fun count(n: AccessibilityNodeInfo?) {
            if (n == null) return
            nodes++
            for (i in 0 until n.childCount) count(n.getChild(i))
        }
        lockRoots().forEach { count(it) }
        return if (nodes < 6) "The lock screen looks hidden from accessibility on this phone."
        else "I could see $nodes items on the lock screen but not the controls."
    }

    // ----- PIN keys -----

    private fun isDigitKey(n: AccessibilityNodeInfo, d: Char): Boolean {
        val txt = n.text?.toString()?.trim().orEmpty()
        val desc = n.contentDescription?.toString()?.trim().orEmpty()
        val id = idName(n)
        val lead = Regex("^$d(\\s|$)")
        return txt == d.toString() || desc == d.toString() ||
            (txt.length <= 8 && lead.containsMatchIn(txt)) || (desc.length <= 8 && lead.containsMatchIn(desc)) ||
            id.endsWith("key$d") || id.endsWith("key_$d") || id.endsWith("digit$d") || id.endsWith("pin_key$d")
    }

    private fun findDigitKey(d: Char): AccessibilityNodeInfo? =
        lockRoots().firstNotNullOfOrNull { r -> findFirst(r) { isDigitKey(it, d) } }

    private suspend fun pressNode(node: AccessibilityNodeInfo): Boolean {
        if (clickNode(node)) return true
        val r = Rect()
        node.getBoundsInScreen(r)
        return !r.isEmpty && tap(r.exactCenterX(), r.exactCenterY())
    }

    private suspend fun pressEnterKey() {
        val hit = lockRoots().firstNotNullOfOrNull { r ->
            findFirst(r) { n ->
                val d = n.contentDescription?.toString().orEmpty()
                val t = n.text?.toString().orEmpty()
                val id = idName(n)
                id.endsWith("key_enter") || id.endsWith("enter_key") || id.endsWith("ok_button") ||
                    listOf("Enter", "OK", "Done", "Confirm").any { l -> d.equals(l, true) || t.equals(l, true) }
            }
        }
        if (hit != null) pressNode(hit)
    }

    // ----- password box -----

    private fun findPasswordField(): AccessibilityNodeInfo? =
        lockRoots().firstNotNullOfOrNull { r ->
            findFirst(r) { n ->
                n.isEditable || n.isPassword ||
                    (idName(n).contains("password", true) && n.className?.toString()?.contains("EditText") == true)
            }
        }

    // ----- pattern pad -----

    private fun gridFrom(r: Rect): List<PointF> {
        val size = minOf(r.width(), r.height()).toFloat()
        val x0 = r.left + (r.width() - size) / 2f
        val y0 = r.top + (r.height() - size) / 2f
        val cell = size / 3f
        return (0 until 9).map { PointF(x0 + (it % 3 + 0.5f) * cell, y0 + (it / 3 + 0.5f) * cell) }
    }

    private fun collect(n: AccessibilityNodeInfo?, pred: (AccessibilityNodeInfo) -> Boolean, out: MutableList<AccessibilityNodeInfo>) {
        if (n == null) return
        if (pred(n)) out += n
        for (i in 0 until n.childCount) collect(n.getChild(i), pred, out)
    }

    /** The nine dot centres in reading order (1 = top-left ... 9 = bottom-right), or null if the pad isn't visible. */
    private fun patternCenters(): List<PointF>? {
        val dm = resources.displayMetrics
        for (root in lockRoots()) {
            // 1) the pad lists its nine dots as child nodes: use their real positions (most accurate)
            val pads = ArrayList<AccessibilityNodeInfo>()
            collect(root, { it.childCount == 9 }, pads)
            for (pad in pads) {
                val pts = ArrayList<PointF>()
                for (i in 0 until 9) {
                    val c = pad.getChild(i) ?: break
                    val r = Rect()
                    c.getBoundsInScreen(r)
                    if (r.isEmpty) break
                    pts += PointF(r.exactCenterX(), r.exactCenterY())
                }
                if (pts.size == 9) return pts.sortedBy { it.y }.chunked(3).flatMap { row -> row.sortedBy { it.x } }
            }

            // 2) the pad itself, found by id, class or (English) description; the biggest one wins
            val hosts = ArrayList<AccessibilityNodeInfo>()
            collect(root, { n ->
                idName(n).contains("pattern", true) || n.className?.toString()?.contains("LockPatternView") == true ||
                    n.contentDescription?.toString()?.contains("pattern", true) == true
            }, hosts)
            val host = hosts.maxByOrNull { n -> val r = Rect(); n.getBoundsInScreen(r); r.width().toLong() * r.height() }
            if (host != null) {
                val r = Rect()
                host.getBoundsInScreen(r)
                if (r.width() > dm.widthPixels * 0.3f && r.height() > dm.widthPixels * 0.3f) return gridFrom(r)
            }

            // 3) any large, square-ish, empty view in the lower part of the screen (works when labels are translated)
            val views = ArrayList<AccessibilityNodeInfo>()
            collect(root, { n ->
                n.className?.toString() == "android.view.View" && n.text == null && n.contentDescription == null
            }, views)
            val guess = views.filter { n ->
                val r = Rect()
                n.getBoundsInScreen(r)
                val w = r.width().toFloat()
                val h = r.height().toFloat()
                w > dm.widthPixels * 0.35f && w < dm.widthPixels * 0.95f && h > 0 && w / h in 0.85f..1.15f &&
                    r.top > dm.heightPixels * 0.2f
            }.maxByOrNull { n -> val r = Rect(); n.getBoundsInScreen(r); r.width().toLong() * r.height() }
            if (guess != null) {
                val r = Rect()
                guess.getBoundsInScreen(r)
                return gridFrom(r)
            }
        }
        return null
    }

    // ----- public: is the code-entry UI on screen yet? -----

    suspend fun credentialUiReady(type: LockType, waitMs: Long): Boolean = when (type) {
        LockType.PIN -> waitFor(waitMs) { findDigitKey('5') != null }
        LockType.PASSWORD -> waitFor(waitMs) { findPasswordField() != null }
        LockType.PATTERN -> waitFor(waitMs) { patternCenters() != null }
        LockType.SWIPE -> true
    }

    // ----- public: enter the code (call only after credentialUiReady) -----

    suspend fun enterPin(pin: String): Outcome {
        for (d in pin) {
            val key = findDigitKey(d) ?: return Outcome(false, "I lost the keypad while typing the PIN")
            if (!pressNode(key)) return Outcome(false, "I couldn't press the $d key")
            delay(170)
        }
        delay(300)
        pressEnterKey()
        return Outcome(true, "PIN entered")
    }

    suspend fun enterPassword(pw: String): Outcome {
        val field = findPasswordField() ?: return Outcome(false, "I lost the password box")
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        delay(250)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, pw) }
        var ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) ok = pasteInto(field, pw)                    // some lock screens refuse set-text but accept paste
        if (!ok) return Outcome(false, "the lock screen wouldn't accept typed text")
        delay(350)
        val box = findPasswordField() ?: field
        if (!box.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) pressEnterKey()
        return Outcome(true, "password entered")
    }

    /** Fallback only: puts the password on the clipboard (marked sensitive), pastes it, then clears the clipboard. */
    private suspend fun pasteInto(field: AccessibilityNodeInfo, text: String): Boolean {
        val cm = getSystemService(ClipboardManager::class.java)
        return try {
            val clip = ClipData.newPlainText("", text)
            if (Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
            cm.setPrimaryClip(clip)
            val pasted = field.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            delay(500)
            pasted
        } finally {
            runCatching { if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip() }
        }
    }

    /** [seq] = dots 1..9 in reading order. */
    suspend fun drawPattern(seq: List<Int>): Outcome {
        if (seq.size < 2) return Outcome(false, "no pattern is saved")
        val centers = patternCenters() ?: return Outcome(false, "I lost the pattern pad")
        val path = Path()
        seq.forEachIndexed { i, dot ->
            val c = centers[(dot - 1).coerceIn(0, 8)]
            if (i == 0) path.moveTo(c.x, c.y) else path.lineTo(c.x, c.y)
        }
        val ok = gesture(path, 260L * seq.size)
        return if (ok) Outcome(true, "pattern drawn") else Outcome(false, "the lock screen blocked the touch gesture")
    }

    // ---------- YouTube video cards ----------

    /**
     * Opens the n-th video in a YouTube list. YouTube labels each video card "... play video", which is far more
     * reliable than guessing by size. Ads and sponsored cards are skipped. Falls back to the generic row picker.
     */
    suspend fun openVideoResult(n: Int, strict: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val cards = ArrayList<AccessibilityNodeInfo>()
        collect(root, { node ->
            val d = node.contentDescription?.toString().orEmpty()
            node.isVisibleToUser && d.contains("play video", ignoreCase = true) &&
                !d.contains("sponsored", ignoreCase = true) && !d.startsWith("Ad ", ignoreCase = true)
        }, cards)
        val ordered = cards.map { c -> val r = Rect(); c.getBoundsInScreen(r); r to c }.sortedBy { it.first.top }
        val pick = ordered.getOrNull(n - 1) ?: return if (strict) false else openResult(n)
        if (clickNode(pick.second)) return true
        return tap(pick.first.exactCenterX(), pick.first.exactCenterY())
    }

    // ---------- Chat helpers (WhatsApp and similar) ----------

    /** Clicks the row showing [text] (a chat or contact), ignoring the search box that also contains it. */
    fun clickRowWithText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val hits = root.findAccessibilityNodeInfosByText(text).filter { !it.isEditable }
        val exact = hits.firstOrNull { it.text?.toString().equals(text, true) }
        for (n in listOfNotNull(exact) + hits) if (clickNode(n)) return true
        return false
    }

    /** Types into the message box (hint or description mentions "message", otherwise the last text field on screen). */
    fun typeInMessageBox(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val fields = ArrayList<AccessibilityNodeInfo>()
        collect(root, { it.isEditable && it.isVisibleToUser }, fields)
        val box = fields.firstOrNull { f ->
            listOf(f.text, f.contentDescription, f.hintText).any { it?.toString()?.contains("message", true) == true }
        } ?: fields.lastOrNull() ?: return false
        box.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // ---------- Settings switches (Wi-Fi / Bluetooth / mobile data) ----------
    suspend fun toggleSwitch(intent: Intent, labels: List<String>, desired: Boolean?): Outcome {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        var sw: AccessibilityNodeInfo? = null
        for (i in 0 until 20) {
            delay(250)
            sw = rootInActiveWindow?.let { findSwitch(it, labels) }
            if (sw != null) break
        }
        val node = sw ?: return Outcome(false, "Couldn't find the switch; this phone's Settings layout may differ.")
        val wasOn = node.isChecked
        if (desired == null || desired != wasOn) {
            if (!clickNode(node)) return Outcome(false, "Found the switch but couldn't press it.")
            delay(500)
        }
        delay(300)
        performGlobalAction(GLOBAL_ACTION_BACK)
        val nowOn = desired ?: !wasOn
        return Outcome(true, if (nowOn) "switched on" else "switched off")
    }

    private fun findSwitch(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        for (label in labels) {
            for (n in root.findAccessibilityNodeInfosByText(label)) {
                var p: AccessibilityNodeInfo? = n
                var depth = 0
                while (p != null && depth < 4) {
                    findFirst(p) { it.isCheckable }?.let { return it }
                    p = p.parent; depth++
                }
            }
        }
        return findFirst(root) { it.isCheckable }
    }

    private fun findFirst(n: AccessibilityNodeInfo, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (pred(n)) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            findFirst(c, pred)?.let { return it }
        }
        return null
    }
}
