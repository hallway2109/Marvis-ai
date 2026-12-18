package com.marvis.ai.core.automation

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import com.marvis.ai.ai.SettingsStore
import com.marvis.ai.core.RuntimeLog

/**
 * One-word device profiles: DND, brightness, media volume and an app to bring forward, all from a single phrase.
 * The first profile saves your current settings; "normal mode" puts them back. Two settings need a one-time special
 * permission from Android (Do Not Disturb access, Modify system settings): Marvis does what it can and opens the right page.
 */
class ProtocolModes(private val ctx: Context, private val settings: SettingsStore, private val launcherPackage: (String) -> String?) {

    private data class Profile(val dnd: Int, val brightnessPct: Int, val mediaPct: Int, val focusKey: String?)
    private data class Snapshot(val dnd: Int, val brightness: Int, val brightnessMode: Int, val media: Int)

    private var snapshot: Snapshot? = null

    private val profiles = mapOf(
        ProtocolMode.STUDY to Profile(NotificationManager.INTERRUPTION_FILTER_PRIORITY, 35, 25, "study"),
        ProtocolMode.GAMING to Profile(NotificationManager.INTERRUPTION_FILTER_PRIORITY, 100, 70, "gaming"),
        ProtocolMode.NIGHT to Profile(NotificationManager.INTERRUPTION_FILTER_ALARMS, 3, 10, "night"),
    )

    /** @return what was done, as one sentence, plus an intent for a permission page to open if something was missing. */
    fun apply(mode: ProtocolMode): Pair<String, Intent?> {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val am = ctx.getSystemService(AudioManager::class.java)
        val done = ArrayList<String>()
        val missing = ArrayList<String>()
        var open: Intent? = null

        if (snapshot == null && mode != ProtocolMode.NORMAL) snapshot = takeSnapshot(nm, am)
        val p = profiles[mode]
        val target = if (mode == ProtocolMode.NORMAL) snapshot else null
        if (mode == ProtocolMode.NORMAL && target == null) return "Already in normal mode." to null

        // Do Not Disturb
        val dnd = p?.dnd ?: target!!.dnd
        if (nm.isNotificationPolicyAccessGranted) {
            runCatching { nm.setInterruptionFilter(dnd); done += if (dnd == NotificationManager.INTERRUPTION_FILTER_ALL) "Do Not Disturb off" else "Do Not Disturb on" }
        } else {
            missing += "Do Not Disturb access"
            open = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
        }

        // Brightness
        if (Settings.System.canWrite(ctx)) {
            runCatching {
                val cr = ctx.contentResolver
                if (p != null) {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (p.brightnessPct * 255 / 100).coerceIn(1, 255))
                    done += "brightness ${p.brightnessPct} percent"
                } else {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target!!.brightness)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, target.brightnessMode)
                    done += "brightness restored"
                }
            }
        } else {
            missing += "permission to change settings"
            if (open == null) open = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}"))
        }

        // Volume
        runCatching {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val v = if (p != null) (max * p.mediaPct / 100).coerceIn(0, max) else target!!.media
            am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
            done += if (p != null) "volume ${p.mediaPct} percent" else "volume restored"
        }

        // App focus
        p?.focusKey?.let { key ->
            val name = settings.focusApp(key).value
            if (name.isNotBlank()) {
                val pkg = launcherPackage(name)
                val i = pkg?.let { ctx.packageManager.getLaunchIntentForPackage(it) }
                if (i != null && Launcher.start(ctx, i)) done += "opened $name" else missing += "the app $name"
            }
        }
        if (mode == ProtocolMode.NORMAL) snapshot = null

        RuntimeLog.add("mode", "${mode.label}: ${done.size} settings applied")
        val said = StringBuilder(if (mode == ProtocolMode.NORMAL) "Back to normal. " else "${mode.label} on. ")
        if (done.isNotEmpty()) said.append(done.joinToString(", ")).append(". ")
        if (missing.isNotEmpty()) said.append("I still need ${missing.joinToString(" and ")}: opening that page now.")
        return said.toString().trim() to open
    }

    private fun takeSnapshot(nm: NotificationManager, am: AudioManager): Snapshot {
        val cr = ctx.contentResolver
        return Snapshot(
            dnd = runCatching { nm.currentInterruptionFilter }.getOrDefault(NotificationManager.INTERRUPTION_FILTER_ALL),
            brightness = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(128),
            brightnessMode = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE) }.getOrDefault(Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC),
            media = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(5),
        )
    }
}
