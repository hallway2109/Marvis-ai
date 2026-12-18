package com.marvis.ai.core.skills

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.marvis.ai.core.automation.Launcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android 10+ only lets the app that HAS FOCUS read the clipboard, so a background service can't. This opens a transparent,
 * UI-less activity for a split second, reads the clipboard while it has focus, and closes. Writing needs no focus.
 */
object ClipboardBridge {
    @Volatile private var pending: CompletableDeferred<String?>? = null

    suspend fun read(ctx: Context, timeoutMs: Long = 4000): String? {
        val d = CompletableDeferred<String?>()
        pending = d
        if (!Launcher.start(ctx, android.content.Intent(ctx, ClipboardActivity::class.java))) { pending = null; return null }
        val r = withTimeoutOrNull(timeoutMs) { d.await() }
        pending = null
        return r
    }

    internal fun deliver(text: String?) { pending?.complete(text) }

    fun write(ctx: Context, text: String) {
        runCatching { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Marvis", text)) }
    }
}

class ClipboardActivity : ComponentActivity() {
    private var done = false
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState) }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        val text = try {
            getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (e: Exception) { null }
        ClipboardBridge.deliver(text)
        finish()
    }

    override fun onDestroy() { if (!done) ClipboardBridge.deliver(null); super.onDestroy() }
}
