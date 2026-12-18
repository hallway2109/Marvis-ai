package com.marvis.ai.core.security

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.marvis.ai.core.automation.Launcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runtime permissions, asked ONLY at the moment a command needs them (camera for vision, location for weather and
 * navigation). A transparent activity shows the system dialog; a denial simply returns false: nothing here ever throws.
 */
object PermissionGate {
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()
    private val ids = AtomicInteger(1)

    fun has(ctx: Context, permission: String) =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    suspend fun request(ctx: Context, permission: String, timeoutMs: Long = 45_000): Boolean {
        if (has(ctx, permission)) return true
        val id = ids.getAndIncrement()
        val answer = CompletableDeferred<Boolean>()
        pending[id] = answer
        val i = Intent(ctx, PermissionActivity::class.java).putExtra("perm", permission).putExtra("id", id)
        if (!Launcher.start(ctx, i)) { pending.remove(id); return false }
        val granted = withTimeoutOrNull(timeoutMs) { answer.await() }
        pending.remove(id)
        return granted == true
    }

    internal fun complete(id: Int, granted: Boolean) { pending.remove(id)?.complete(granted) }
}

/** Transparent: it only exists to show the system permission dialog on top of whatever is on screen. */
class PermissionActivity : ComponentActivity() {
    private var id = 0
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getIntExtra("id", 0)
        val perm = intent.getStringExtra("perm")
        if (perm == null) { PermissionGate.complete(id, false); finish(); return }
        val launcher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            PermissionGate.complete(id, ok)
            finish()
        }
        launcher.launch(perm)
    }
    override fun onDestroy() {
        PermissionGate.complete(id, false)      // no-op if already answered
        super.onDestroy()
    }
}
