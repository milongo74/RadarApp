package com.radarapp.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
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

class HybridLocationProvider(private val context: Context) {

    fun locationUpdates(intervalMs: Long = 1000L): Flow<GpsFix> = callbackFlow {
        val useFused = isGooglePlayServicesAvailable()
        var lastFix: GpsFix? = null
        var lastGpsTimeMs = 0L

        fun emitLocation(loc: Location, sourceLabel: String) {
            if (loc.latitude == 0.0 && loc.longitude == 0.0) return
            // Ignore coarse network locations once GPS is active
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

            // Fallback speed & bearing derivation for car head units whose GPS driver omits them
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

        if (useFused) {
            val fusedClient: FusedLocationProviderClient =
                LocationServices.getFusedLocationProviderClient(context)
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
                .setMinUpdateIntervalMillis(500L)
                .setMinUpdateDistanceMeters(0f)
                .build()

            val callback = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    val loc = result.lastLocation ?: return
                    emitLocation(loc, "Fused GPS")
                }
            }

            val startedFused = startFused(fusedClient, request, callback)
            if (startedFused) {
                awaitClose { fusedClient.removeLocationUpdates(callback) }
                return@callbackFlow
            }
        }

        // Fallback to native Android LocationManager (works on any Android car head unit without GMS)
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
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

        startLocationManager(locationManager, intervalMs, listener)
        awaitClose {
            runCatching { locationManager.removeUpdates(listener) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startFused(
        client: FusedLocationProviderClient,
        request: LocationRequest,
        callback: LocationCallback
    ): Boolean = runCatching {
        client.requestLocationUpdates(request, callback, Looper.getMainLooper())
        true
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun startLocationManager(
        manager: LocationManager,
        intervalMs: Long,
        listener: LocationListener
    ) {
        if (runCatching { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            runCatching {
                manager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    intervalMs,
                    0f,
                    listener,
                    Looper.getMainLooper()
                )
            }
        }
        if (runCatching { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            runCatching {
                manager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    intervalMs * 3,
                    10f,
                    listener,
                    Looper.getMainLooper()
                )
            }
        }
    }

    private fun isGooglePlayServicesAvailable(): Boolean = runCatching {
        GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }.getOrDefault(false)
}
