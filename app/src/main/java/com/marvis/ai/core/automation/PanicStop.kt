package com.marvis.ai.core.automation

import android.view.KeyEvent
import android.os.SystemClock
import com.marvis.ai.MarvisApp
import com.marvis.ai.core.RuntimeLog
import kotlin.math.abs

/**
 * Hardware panic stop: pressing Volume Up and Volume Down together immediately cancels the running AI call, speech,
 * every automation step and any Watch & Learn replay. Needs the accessibility service (it receives key events).
 * The keys still do their normal job; the first press may nudge the volume by one step.
 */
object PanicStop {
    private var upAt = 0L
    private var downAt = 0L
    private var fired = false

    /** Feed every key event from AccessibilityService.onKeyEvent. Always returns false: never swallows a key. */
    fun onKey(e: KeyEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        if (e.keyCode != KeyEvent.KEYCODE_VOLUME_UP && e.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val isUp = e.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        if (e.action == KeyEvent.ACTION_DOWN) { if (isUp) upAt = now else downAt = now }
        else if (e.action == KeyEvent.ACTION_UP) { if (isUp) upAt = 0 else downAt = 0; if (upAt == 0L && downAt == 0L) fired = false }
        if (!fired && upAt != 0L && downAt != 0L && abs(upAt - downAt) < 700) { fired = true; trigger() }
        return false
    }

    fun trigger() {
        WatchLearn.halt()
        runCatching {
            val brain = MarvisApp.instance.brain
            brain.cancelAll()
            brain.say("Stopped.")
        }
        RuntimeLog.add("panic", "PANIC STOP: all automation halted")
    }
}
