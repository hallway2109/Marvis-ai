package com.marvis.ai.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import com.marvis.ai.live.awaitCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Plain-language phone health checks: network, storage, memory, battery. Everything is read locally. */
class Diagnostics(private val ctx: Context) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()

    suspend fun network(): String = withContext(Dispatchers.IO) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
            ?: return@withContext "I can't read the network state on this phone."
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?: return@withContext "There is no active network: Wi-Fi and mobile data both look off or disconnected."
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "a network"
        }
        val parts = mutableListOf("Connected through $type")
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            parts += "but Android says it has no working internet (a login page, an empty data plan or a router problem)"
        }
        val ms: Long? = try {
            val t0 = SystemClock.elapsedRealtime()
            val req = Request.Builder().url("https://connectivitycheck.gstatic.com/generate_204").build()
            http.newCall(req).awaitCancellable().use { r -> if (r.isSuccessful) SystemClock.elapsedRealtime() - t0 else null }
        } catch (e: IOException) { null }
        parts += when {
            ms == null -> "I couldn't reach the test server"
            ms < 150 -> "response time is excellent (${ms} ms)"
            ms < 400 -> "response time is good (${ms} ms)"
            ms < 1000 -> "response time is slow (${ms} ms)"
            else -> "response time is very slow (${ms} ms)"
        }
        if (type == "Wi-Fi") {
            @Suppress("DEPRECATION")
            val rssi = ctx.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.rssi
            if (rssi != null && rssi != -127) {
                parts += "Wi-Fi signal is " + when { rssi > -55 -> "excellent"; rssi > -67 -> "good"; rssi > -78 -> "fair"; else -> "weak, move closer to the router" }
            }
        }
        val mbps = caps.linkDownstreamBandwidthKbps / 1000
        if (mbps > 0) parts += "Android estimates about $mbps Mbps down"
        parts.joinToString(". ") + "."
    }

    fun storage(): String {
        val st = StatFs(Environment.getDataDirectory().path)
        val total = st.totalBytes.coerceAtLeast(1)
        val free = st.availableBytes
        val usedPct = ((total - free) * 100 / total).toInt()
        val low = if (free < total / 10) " That is low: under 10% free makes phones slow and apps crash." else ""
        return "Storage: ${gb(free)} free of ${gb(total)} ($usedPct% used).$low"
    }

    fun memory(): String {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return "I can't read memory on this phone."
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val low = if (mi.lowMemory) " Android reports LOW memory right now: close heavy apps." else ""
        return "Memory: ${gb(mi.availMem)} free of ${gb(mi.totalMem)}.$low"
    }

    fun battery(): String {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return "I can't read the battery."
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        val health = when (i.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheating"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_COLD -> "too cold"
            else -> "unknown"
        }
        return "Battery: $level%${if (charging) ", charging" else ""}, ${"%.1f".format(Locale.US, temp)} degrees, health $health."
    }

    suspend fun all(): String = listOf(network(), storage(), memory(), battery()).joinToString("\n")

    private fun gb(bytes: Long) = "%.1f GB".format(Locale.US, bytes / 1_073_741_824.0)
}
