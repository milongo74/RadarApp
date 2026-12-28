package com.radarapp.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.HandlerThread
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.radarapp.engine.GeoMath
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

data class GpsFix(
    val lat: Double,
    val lon: Double,
    val speedKmh: Float,
    val bearingDeg: Float,
    val hasBearing: Boolean,
    val accuracyMeters: Float,
    val timestampMs: Long,
    val providerName: String
)

/**
 * Car-head-unit-safe location provider:
 * - Runs ALL GPS callbacks on a dedicated background HandlerThread so GPS driver IPC
 *   can NEVER block or ANR the main UI thread.
 * - Prefers native Android LocationManager (GPS_PROVIDER) directly, avoiding Google Play Services
 *   FusedLocationProvider hangs/ANRs common on Android car head units.
 * - Falls back to FusedLocationProviderClient only if native GPS_PROVIDER cannot be registered.
 */
class HybridLocationProvider(private val context: Context) {

    fun locationUpdates(intervalMs: Long = 1000L): Flow<GpsFix> = callbackFlow {
        val gpsThread = HandlerThread("RadarGpsThread").apply { start() }
        val gpsLooper = gpsThread.looper

        var lastFix: GpsFix? = null
        var lastGpsTimeMs = 0L

        fun emitLocation(loc: Location, sourceLabel: String) {
            if (loc.latitude == 0.0 && loc.longitude == 0.0) return
            val now = if (loc.time > 0L) loc.time else System.currentTimeMillis()
            if (loc.provider == LocationManager.NETWORK_PROVIDER && now - lastGpsTimeMs < 15_000L) {
                return
            }
            if (loc.provider == LocationManager.GPS_PROVIDER || sourceLabel == "Fused GPS") {
                lastGpsTimeMs = now
            }

            val prev = lastFix
            var speedKmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
            var bearing = if (loc.hasBearing()) ((loc.bearing % 360f) + 360f) % 360f else 0f
            var hasBearing = loc.hasBearing() && speedKmh >= 4f

            if (prev != null) {
                val dtSec = ((now - prev.timestampMs).coerceAtLeast(1L)) / 1000.0
                val movedM = GeoMath.distanceMeters(prev.lat, prev.lon, loc.latitude, loc.longitude)
                if (!loc.hasSpeed() && dtSec in 0.3..10.0 && movedM > 2.0) {
                    speedKmh = ((movedM / dtSec) * 3.6).toFloat().coerceAtMost(260f)
                }
                if (!hasBearing && movedM >= 6.0) {
                    bearing = GeoMath.bearingDegrees(prev.lat, prev.lon, loc.latitude, loc.longitude)
                    hasBearing = true
                } else if (!hasBearing && prev.hasBearing && speedKmh < 4f) {
                    bearing = prev.bearingDeg
                    hasBearing = true
                }
            }

            val fix = GpsFix(
                lat = loc.latitude,
                lon = loc.longitude,
                speedKmh = speedKmh.coerceAtLeast(0f),
                bearingDeg = bearing,
                hasBearing = hasBearing,
                accuracyMeters = if (loc.hasAccuracy()) loc.accuracy else 99f,
                timestampMs = now,
                providerName = sourceLabel
            )
            lastFix = fix
            trySend(fix)
        }

        // 1) Primary: Native Android LocationManager on dedicated background HandlerThread
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val label = if (location.provider == LocationManager.GPS_PROVIDER) "GPS nativo" else "Red"
                emitLocation(location, label)
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }

        val nativeStarted = locationManager != null &&
            startLocationManager(locationManager, intervalMs, listener, gpsLooper)

        if (nativeStarted) {
            awaitClose {
                runCatching { locationManager?.removeUpdates(listener) }
                runCatching { gpsThread.quitSafely() }
            }
            return@callbackFlow
        }

        // 2) Fallback: FusedLocationProviderClient (only if native LocationManager was unavailable)
        var fusedClient: FusedLocationProviderClient? = null
        var fusedCallback: LocationCallback? = null
        if (isGooglePlayServicesAvailable()) {
            val client = LocationServices.getFusedLocationProviderClient(context)
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
                .setMinUpdateIntervalMillis(500L)
                .setMinUpdateDistanceMeters(0f)
                .build()
            val cb = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    val loc = result.lastLocation ?: return
                    emitLocation(loc, "Fused GPS")
                }
            }
            if (startFused(client, request, cb, gpsLooper)) {
                fusedClient = client
                fusedCallback = cb
            }
        }

        awaitClose {
            if (fusedClient != null && fusedCallback != null) {
                runCatching { fusedClient.removeLocationUpdates(fusedCallback) }
            }
            runCatching { gpsThread.quitSafely() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationManager(
        manager: LocationManager,
        intervalMs: Long,
        listener: LocationListener,
        looper: android.os.Looper
    ): Boolean {
        var startedAny = false
        if (runCatching { manager.allProviders.contains(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            val ok = runCatching {
                manager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    intervalMs,
                    0f,
                    listener,
                    looper
                )
                true
            }.getOrDefault(false)
            if (ok) startedAny = true
        }
        if (runCatching { manager.allProviders.contains(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            val ok = runCatching {
                manager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    intervalMs * 3,
                    10f,
                    listener,
                    looper
                )
                true
            }.getOrDefault(false)
            if (ok) startedAny = true
        }
        return startedAny
    }

    @SuppressLint("MissingPermission")
    private fun startFused(
        client: FusedLocationProviderClient,
        request: LocationRequest,
        callback: LocationCallback,
        looper: android.os.Looper
    ): Boolean = runCatching {
        client.requestLocationUpdates(request, callback, looper)
        true
    }.getOrDefault(false)

    private fun isGooglePlayServicesAvailable(): Boolean = runCatching {
        GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }.getOrDefault(false)
}
