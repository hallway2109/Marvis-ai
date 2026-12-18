package com.marvis.ai.core.automation

import android.content.Context
import android.content.Intent
import com.marvis.ai.device.MarvisAccessibilityService

/** Starts an activity from a service. Android blocks background starts; the accessibility service context is exempt. */
object Launcher {
    fun start(ctx: Context, intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (MarvisAccessibilityService.instance ?: ctx).startActivity(intent)
        true
    } catch (e: Exception) { false }
}
