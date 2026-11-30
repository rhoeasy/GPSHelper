package com.example.gps

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.Looper
import android.util.Log
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/**
 * Foreground-service-owned wrapper around Google Play Services [FusedLocationProviderClient].
 *
 * Requests high-accuracy, zero-delay location updates (speed, altitude, heading/bearing)
 * directly from the running foreground `location` Service context and streams each fix into
 * [onLocationUpdate]. Gracefully tolerates devices without Google Play Services so native
 * Android GNSS continues uninterrupted.
 */
internal class FusedLocationTracker(
    private val context: Context,
    private val onLocationUpdate: (Location) -> Unit
) {
    private var client: FusedLocationProviderClient? = null
    private var isStarted = false

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val locations = result.locations
            if (locations.isNotEmpty()) {
                for (loc in locations) {
                    onLocationUpdate(loc)
                }
            } else {
                result.lastLocation?.let(onLocationUpdate)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (isStarted) return true
        if (!GpsRepository.hasLocationPermission(context)) return false

        val fusedClient = runCatching { clientFactory(context) }
            .onFailure { Log.w(TAG, "FusedLocationProviderClient unavailable on this device", it) }
            .getOrNull()
            ?: return false

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, UPDATE_INTERVAL_MS)
            .setMinUpdateIntervalMillis(MIN_UPDATE_INTERVAL_MS)
            .setMinUpdateDistanceMeters(MIN_UPDATE_DISTANCE_M)
            .setMaxUpdateDelayMillis(0L)
            .setWaitForAccurateLocation(false)
            .build()

        return runCatching {
            fusedClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
                .addOnFailureListener { e ->
                    Log.w(TAG, "FusedLocationProviderClient requestLocationUpdates failed", e)
                }
            fusedClient.lastLocation
                .addOnSuccessListener { last ->
                    if (isStarted && last != null) {
                        onLocationUpdate(last)
                    }
                }
            client = fusedClient
            isStarted = true
            Log.i(TAG, "FusedLocationProviderClient started (high accuracy, ${UPDATE_INTERVAL_MS}ms)")
            true
        }.onFailure { e ->
            Log.w(TAG, "Could not start FusedLocationProviderClient updates", e)
        }.getOrDefault(false)
    }

    fun renew(): Boolean {
        stop()
        return start()
    }

    fun stop() {
        val activeClient = client
        client = null
        val wasStarted = isStarted
        isStarted = false
        if (wasStarted && activeClient != null) {
            runCatching {
                activeClient.removeLocationUpdates(locationCallback)
            }.onFailure { e ->
                Log.w(TAG, "Failed to remove FusedLocationProviderClient updates", e)
            }
            Log.i(TAG, "FusedLocationProviderClient stopped")
        }
    }

    companion object {
        private const val TAG = "FusedLocationTracker"
        internal const val UPDATE_INTERVAL_MS = 500L
        internal const val MIN_UPDATE_INTERVAL_MS = 250L
        private const val MIN_UPDATE_DISTANCE_M = 0f

        @Volatile
        internal var clientFactory: (Context) -> FusedLocationProviderClient = { ctx ->
            LocationServices.getFusedLocationProviderClient(ctx)
        }
    }
}
