package com.marvis.ai.core.automation

import android.Manifest
import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Task
import com.marvis.ai.core.security.PermissionGate
import com.marvis.ai.live.FreeApis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

data class Place(val lat: Double, val lon: Double, val label: String)

/**
 * Live location, Play-Store safe: the permission is requested only when a command needs it (weather here, "where am I",
 * air quality), and only the APPROXIMATE permission is asked for: a city and area are all Marvis needs.
 * A denial returns null; nothing throws.
 */
class LocationHelper(private val ctx: Context, private val apis: FreeApis) {

    suspend fun current(): Place? {
        if (!PermissionGate.request(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)) return null
        val client = LocationServices.getFusedLocationProviderClient(ctx)
        val loc = try {
            withTimeoutOrNull(8_000) { client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null).awaitOrNull() }
                ?: client.lastLocation.awaitOrNull()
        } catch (e: SecurityException) { null } ?: return null
        val label = reverse(loc.latitude, loc.longitude) ?: "your current location"
        return Place(loc.latitude, loc.longitude, label)
    }

    private suspend fun reverse(lat: Double, lon: Double): String? {
        fromGeocoder(lat, lon)?.let { return it }
        return apis.reverse(lat, lon)
    }

    private suspend fun fromGeocoder(lat: Double, lon: Double): String? {
        if (!Geocoder.isPresent()) return null
        val geo = Geocoder(ctx, Locale.getDefault())
        val addr: Address? = if (Build.VERSION.SDK_INT >= 33) {
            suspendCancellableCoroutine<Address?> { cont ->
                geo.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) { if (cont.isActive) cont.resume(addresses.firstOrNull()) }
                    override fun onError(errorMessage: String?) { if (cont.isActive) cont.resume(null) }
                })
            }
        } else withContext(Dispatchers.IO) {
            @Suppress("DEPRECATION") try { geo.getFromLocation(lat, lon, 1)?.firstOrNull() } catch (e: Exception) { null }
        }
        addr ?: return null
        return listOf(addr.subLocality, addr.locality ?: addr.subAdminArea).filterNotNull().filter { it.isNotBlank() }.distinct()
            .joinToString(", ").takeIf { it.isNotBlank() }
    }
}

/** Play Services Task -> suspend, null on failure or cancel. */
private suspend fun <T> Task<T>.awaitOrNull(): T? = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { if (cont.isActive) cont.resume(it) }
    addOnFailureListener { if (cont.isActive) cont.resume(null) }
    addOnCanceledListener { if (cont.isActive) cont.resume(null) }
}
