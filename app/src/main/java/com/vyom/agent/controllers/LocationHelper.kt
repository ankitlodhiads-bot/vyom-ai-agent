package com.vyom.agent.controllers

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class ResolvedLocation(
    val placeName: String,
    val lat: Double,
    val lon: Double,
    val fromGps: Boolean
)

class LocationHelper(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    suspend fun getCurrentLocation(): ResolvedLocation? = withContext(Dispatchers.IO) {
        // 1. Try real device GPS / Network location first
        if (hasLocationPermission()) {
            val loc = getDeviceLocation()
            if (loc != null) {
                val place = reverseGeocode(loc.latitude, loc.longitude) ?: "your area"
                return@withContext ResolvedLocation(place, loc.latitude, loc.longitude, fromGps = true)
            }
        }
        // 2. Fallback to zero-key HTTPS IP geolocation
        return@withContext detectByIp()
    }

    @SuppressLint("MissingPermission")
    private suspend fun getDeviceLocation(): Location? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )

        val now = System.currentTimeMillis()
        var bestLast: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            val isFresh = (now - loc.time) < 30 * 60_000L
            if (isFresh && (bestLast == null || loc.accuracy < bestLast.accuracy)) {
                bestLast = loc
            }
        }
        if (bestLast != null) return bestLast

        // Request a quick one-shot location fix (up to 3.5 seconds) if last-known is stale
        val activeProvider = when {
            runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) -> LocationManager.NETWORK_PROVIDER
            runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false) -> LocationManager.GPS_PROVIDER
            else -> null
        }

        if (activeProvider != null) {
            val fresh = withTimeoutOrNull(3500L) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            runCatching { lm.removeUpdates(this) }
                            if (cont.isActive) cont.resume(location)
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                        override fun onProviderEnabled(provider: String) = Unit
                        override fun onProviderDisabled(provider: String) = Unit
                    }
                    runCatching {
                        lm.requestLocationUpdates(activeProvider, 0L, 0f, listener, Looper.getMainLooper())
                        cont.invokeOnCancellation { runCatching { lm.removeUpdates(listener) } }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
            if (fresh != null) return fresh
        }

        // Last resort: return oldest known location if any exists
        return providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocode(lat: Double, lon: Double): String? {
        if (!Geocoder.isPresent()) return null
        return runCatching {
            val geocoder = Geocoder(context, Locale.getDefault())
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                geocoder.getFromLocation(lat, lon, 1)
            } else {
                geocoder.getFromLocation(lat, lon, 1)
            }
            val addr = list?.firstOrNull() ?: return@runCatching null
            val area = addr.subLocality?.takeIf { it.isNotBlank() }
            val city = addr.locality?.takeIf { it.isNotBlank() }
                ?: addr.subAdminArea?.takeIf { it.isNotBlank() }
                ?: addr.adminArea?.takeIf { it.isNotBlank() }
            when {
                area != null && city != null && !area.equals(city, ignoreCase = true) -> "$area, $city"
                city != null -> city
                area != null -> area
                else -> null
            }
        }.getOrNull()
    }

    private fun detectByIp(): ResolvedLocation? {
        val req = Request.Builder()
            .url("https://ipwho.is/")
            .header("User-Agent", "VyomPersonalAgent/1.0")
            .build()
        return runCatching {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@runCatching null
                val json = JSONObject(r.body?.string() ?: return@runCatching null)
                if (!json.optBoolean("success", false)) return@runCatching null
                val city = json.optString("city").ifBlank { json.optString("region", "your area") }
                ResolvedLocation(city, json.optDouble("latitude"), json.optDouble("longitude"), fromGps = false)
            }
        }.getOrNull()
    }
}
