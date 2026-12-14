package com.marvis.ai.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.marvis.ai.ai.TroubleTopic

/** What to say, what to show, and which Android page to open for a common phone problem. */
data class TroubleResult(val spoken: String, val steps: String, val open: Intent?)

/**
 * Structured troubleshooting flows. Marvis runs the real checks first (network, storage, memory, battery),
 * says the short version aloud, shows the numbered steps in the captions and opens the right Android page.
 * It guides; it never touches anyone's account.
 */
class Troubleshooter(private val ctx: Context, private val diag: Diagnostics) {

    suspend fun run(topic: TroubleTopic, app: String, appPkg: String?): TroubleResult = when (topic) {
        TroubleTopic.FACEBOOK_RECOVERY -> facebook()
        TroubleTopic.APP_CRASH -> crash(app, appPkg)
        TroubleTopic.NETWORK -> network()
        TroubleTopic.STORAGE -> storage()
        TroubleTopic.SLOW_PHONE -> slow()
    }

    private fun facebook() = TroubleResult(
        spoken = "I can't recover or open an account for you, but I'm opening Facebook's official recovery page. " +
            "Enter your email or phone number, follow the code Facebook sends, and never share that code with anyone. The full steps are on screen.",
        steps = """
            Facebook account recovery (official steps)
            1. On the page I opened (facebook.com/login/identify), enter the email, phone number or username of your account.
            2. Pick where Facebook should send the code (email or SMS) and enter it. Never give this code to anyone.
            3. Set a new password. Choose "Log out of other devices".
            4. If you no longer have that email or phone: tap "No longer have access to these?" and follow the identity check (trusted contacts or an ID).
            5. If you think the account was hacked, use facebook.com/hacked instead, and then check Security and login for unknown devices.
            6. Turn on two-factor authentication afterwards.
            Warning: nobody can "recover" an account for money or through a chat. Anyone who offers is a scammer.
        """.trimIndent(),
        open = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.facebook.com/login/identify")),
    )

    private suspend fun crash(app: String, pkg: String?): TroubleResult {
        val name = app.replaceFirstChar { it.uppercase() }
        return TroubleResult(
            spoken = "Let's fix $name. I'm opening its app info page. Clear its cache there, update it in the Play Store, and restart the phone if it still crashes. Steps are on screen.",
            steps = """
                Fixing $name when it crashes or won't open
                1. Update it: Play Store > Manage apps > Updates. Also update Android System WebView.
                2. In the app info page I opened: Force stop, then Storage > Clear cache (not "Clear data", that logs you out).
                3. Free some space (below 10% free breaks apps).  ${diag.storage()}
                4. Restart the phone.
                5. Still crashing: uninstall and reinstall it (save its data or chats first).
                6. If it only crashes after an update, tell the developer and wait for a fix.
                ${diag.memory()}
            """.trimIndent(),
            open = pkg?.let { Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$it")) },
        )
    }

    private suspend fun network(): TroubleResult {
        val report = diag.network()
        return TroubleResult(
            spoken = report + " The fixes to try are on screen.",
            steps = """
                Fixing internet problems
                Result: $report
                1. Switch airplane mode on for 10 seconds, then off.
                2. Wi-Fi: forget the network and join it again. Restart the router.
                3. Try mobile data instead (and the other way round) to see which one is bad.
                4. Settings > Network > Private DNS: set it to Automatic or "dns.google".
                5. Turn off any VPN.
                6. Last resort: Settings > System > Reset > Reset Wi-Fi, mobile and Bluetooth.
            """.trimIndent(),
            open = Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )
    }

    private fun storage(): TroubleResult {
        val report = diag.storage()
        return TroubleResult(
            spoken = report + " I'm opening storage settings. The cleanup steps are on screen.",
            steps = """
                Freeing up storage
                Result: $report
                1. Settings > Storage: look at what is biggest.
                2. Clear cache of the heaviest apps (Instagram, Chrome, WhatsApp, YouTube).
                3. Delete old downloads and WhatsApp media you don't need.
                4. Back up photos and videos to the cloud, then remove them from the phone.
                5. Uninstall apps you don't use.
                6. Say "clean house protocol" and I'll end background apps to free memory.
            """.trimIndent(),
            open = Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        )
    }

    private suspend fun slow(): TroubleResult {
        val facts = listOf(diag.storage(), diag.memory(), diag.battery()).joinToString("\n")
        return TroubleResult(
            spoken = "I checked storage, memory and battery. The numbers and the fixes are on screen. A restart and some free space solve most slow phones.",
            steps = """
                Speeding up a slow or hot phone
                $facts
                1. Restart the phone.
                2. Keep at least 15% storage free.
                3. Update Android and your apps.
                4. Uninstall or disable apps you never use.
                5. Hot phone: take off the case, stop charging while gaming, stay out of direct sun.
                6. Say "clean house protocol" to end background apps.
            """.trimIndent(),
            open = null,
        )
    }
}
