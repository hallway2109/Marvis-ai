package com.marvis.ai.core.watchdog

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.marvis.ai.MainActivity
import com.marvis.ai.MarvisApp
import com.marvis.ai.core.RuntimeLog
import com.marvis.ai.device.MarvisAccessibilityService
import com.marvis.ai.device.MarvisOverlayService
import com.marvis.ai.voice.MarvisVoiceService
import java.util.concurrent.TimeUnit

/**
 * Self-healing, with no polling loop: checks run only on EVENTS (boot, app update, screen on / unlock, the accessibility
 * service disconnecting) plus WorkManager's own 15-minute maintenance window. What each check can really do:
 *  - Floating orb: restarted automatically when Android allows it, otherwise you get a one-tap notification.
 *  - Accessibility service: Android owns it and no app may re-enable it, so Marvis can only tell you (after two checks, no spam).
 *  - Microphone service: Android 14 forbids starting it from the background, so you get a one-tap "resume listening".
 */
object Watchdog {
    private const val PERIODIC = "marvis_watchdog"
    private const val NOW = "marvis_watchdog_now"
    private const val CHANNEL = "watchdog"
    private const val PREFS = "marvis_watchdog"

    fun schedule(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build())
    }

    /** One immediate check (an event just happened). Repeated calls collapse into one. */
    fun checkSoon(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<WatchdogWorker>().build())
    }

    private fun accessibilityEnabled(ctx: Context): Boolean {
        val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val me = ComponentName(ctx, MarvisAccessibilityService::class.java).flattenToString()
        return list.split(':').any { it.equals(me, ignoreCase = true) }
    }

    fun heal(ctx: Context) {
        val app = ctx.applicationContext as MarvisApp
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // 1. floating orb
        if (app.settings.overlayOn.value && Settings.canDrawOverlays(ctx) && !MarvisOverlayService.running) {
            val ok = runCatching { MarvisOverlayService.start(ctx) }.isSuccess
            RuntimeLog.add("watchdog", if (ok) "Floating orb restarted" else "Floating orb could not restart")
            if (!ok) notify(ctx, 31, "Marvis's floating orb stopped. Tap to bring it back.", Intent(ctx, MainActivity::class.java))
        }

        // 2. accessibility: only report, and only when it stays broken
        val a11yBad = accessibilityEnabled(ctx) && MarvisAccessibilityService.instance == null
        val strikes = if (a11yBad) prefs.getInt("a11y_strikes", 0) + 1 else 0
        prefs.edit().putInt("a11y_strikes", strikes).apply()
        if (a11yBad && strikes == 2) {
            RuntimeLog.add("watchdog", "Accessibility service is disconnected")
            notify(ctx, 32, "Marvis's accessibility service stopped. Tap to switch it back on.", Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        // 3. microphone service
        if (app.settings.alwaysOn.value && !MarvisVoiceService.running &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            RuntimeLog.add("watchdog", "Listening stopped")
            notify(ctx, 33, "Marvis stopped listening. Tap to resume.", Intent(ctx, MainActivity::class.java))
        }
    }

    private fun notify(ctx: Context, id: Int, text: String, open: Intent) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Marvis health", NotificationManager.IMPORTANCE_LOW))
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(id, NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Marvis").setContentText(text).setContentIntent(pi).setAutoCancel(true).build())
    }
}

class WatchdogWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        runCatching { Watchdog.heal(applicationContext) }
        return Result.success()
    }
}

/** BOOT_COMPLETED and MY_PACKAGE_REPLACED: re-arm the watchdog. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Watchdog.schedule(context)
        Watchdog.checkSoon(context)
    }
}
