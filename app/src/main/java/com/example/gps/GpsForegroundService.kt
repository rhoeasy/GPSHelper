package com.example.gps

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.track.TrackRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Dedicated Bound + Started Foreground Location Service (`FOREGROUND_SERVICE_TYPE_LOCATION`).
 *
 * Binds directly to [GpsRepository] using this live foreground [Service] context so Android 12+
 * and OEM power managers keep GNSS / fused location updates active when the app moves to the
 * background (even when the floating HUD overlay and track recorder are not running).
 *
 * Exposes a [LocalBinder] so [MainActivity] can bind to the running service, observe live
 * [gpsData], and control background GPS keep-alive without duplicating notifications when
 * [com.example.overlay.FloatingGpsService] takes over foreground ownership.
 */
class GpsForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): GpsForegroundService = this@GpsForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var notificationManager: NotificationManager? = null
    private var notificationJob: Job? = null
    private var locationWatchdog: Job? = null
    private var fusedLocationTracker: FusedLocationTracker? = null
    private var isForegroundStarted = false
    private var lastNotificationUpdateMs = 0L
    private var lastNotificationFixStatus: GpsFixStatus? = null

    val gpsData: StateFlow<GpsData>
        get() = GpsRepository.gpsData

    val locationTelemetry: StateFlow<LocationTelemetry>
        get() = GpsRepository.locationTelemetry

    val isForegroundActive: Boolean
        get() = isForegroundStarted

    override fun onCreate() {
        super.onCreate()
        GpsRepository.ensurePrefsLoaded(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // Sticky restart after OS process kill: restore only if background keep-alive is enabled
            // and FloatingGpsService is not already owning the location foreground session.
            val shouldRestore = GpsRepository.backgroundGpsKeepAlive.value &&
                !GpsRepository.isOverlayRunning.value &&
                !TrackRecorder.snapshot.value.isActive
            Log.i(TAG, "Sticky restart requested for GpsForegroundService; restore=$shouldRestore")
            return if (shouldRestore) {
                startForegroundTracking()
            } else {
                stopForegroundAndSelf()
            }
        }

        return when (intent.action) {
            ACTION_STOP, ACTION_STOP_FOR_HANDOVER -> {
                Log.i(TAG, "Stopping GpsForegroundService (${intent.action})")
                stopForegroundAndSelf()
            }

            ACTION_START, null -> startForegroundTracking()

            else -> {
                if (isForegroundStarted) START_STICKY else stopForegroundAndSelf()
            }
        }
    }

    /**
     * Bound client hook to confirm GPS tracking is actively bound to this foreground service.
     */
    fun ensureLocationUpdatesActive() {
        if (!GpsRepository.hasLocationPermission(this)) return
        if (isForegroundStarted) {
            GpsRepository.startTracking(this, CLIENT_ID)
        }
    }

    /**
     * Bound client hook to cleanly shut down background GPS keep-alive.
     */
    fun stopBackgroundTracking() {
        stopForegroundAndSelf()
    }

    private fun startForegroundTracking(): Int {
        if (!GpsRepository.hasLocationPermission(this)) {
            Log.w(TAG, "Cannot start GpsForegroundService: missing location permission")
            return stopForegroundAndSelf()
        }

        if (!isForegroundStarted) {
            val initialNotification = buildNotification(
                gpsData = GpsRepository.gpsData.value,
                unit = GpsRepository.speedUnit.value
            )
            try {
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIFICATION_ID, initialNotification, fgsType)
                isForegroundStarted = true
                _isRunning.value = true
                Log.i(TAG, "GpsForegroundService entered foreground (type=location)")
            } catch (se: SecurityException) {
                Log.e(TAG, "SecurityException starting GpsForegroundService", se)
                return stopForegroundAndSelf()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to promote GpsForegroundService to foreground", e)
                return stopForegroundAndSelf()
            }
        }

        // Bind both FusedLocationProviderClient and native LocationManager directly to this live
        // foreground Service context so Android 12+ and OEM power managers keep speed, altitude,
        // and heading updates flowing in the background.
        GpsRepository.startTracking(this, CLIENT_ID)
        if (fusedLocationTracker == null) {
            fusedLocationTracker = FusedLocationTracker(this) { location ->
                GpsRepository.onFusedLocationUpdate(location)
            }
        }
        fusedLocationTracker?.start()
        startWatchdogIfNeeded()
        startNotificationObserverIfNeeded()
        refreshNotificationNow()
        return START_STICKY
    }

    private fun stopForegroundAndSelf(): Int {
        locationWatchdog?.cancel()
        locationWatchdog = null
        notificationJob?.cancel()
        notificationJob = null
        fusedLocationTracker?.stop()
        fusedLocationTracker = null
        if (isForegroundStarted) {
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            isForegroundStarted = false
        }
        _isRunning.value = false
        GpsRepository.stopTracking(CLIENT_ID)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (isForegroundStarted) {
            Log.i(TAG, "App task removed while GpsForegroundService is active; renewing GPS subscription")
            GpsRepository.recoverForegroundTracking(this, CLIENT_ID, force = true)
            fusedLocationTracker?.renew()
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "GpsForegroundService destroyed")
        serviceScope.cancel()
        fusedLocationTracker?.stop()
        fusedLocationTracker = null
        isForegroundStarted = false
        _isRunning.value = false
        GpsRepository.stopTracking(CLIENT_ID)
        super.onDestroy()
    }

    private fun startWatchdogIfNeeded() {
        if (locationWatchdog != null) return
        locationWatchdog = serviceScope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                GpsRepository.recoverForegroundTracking(this@GpsForegroundService, CLIENT_ID)
            }
        }
    }

    private fun startNotificationObserverIfNeeded() {
        if (notificationJob != null) return
        notificationJob = serviceScope.launch {
            combine(GpsRepository.gpsData, GpsRepository.speedUnit) { gps, unit ->
                gps to unit
            }.collect { (gps, unit) ->
                maybeUpdateNotification(gps, unit)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_bg_gps_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_bg_gps_channel_desc)
                setShowBadge(false)
            }
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun refreshNotificationNow() {
        if (!isForegroundStarted) return
        val gps = GpsRepository.gpsData.value
        val unit = GpsRepository.speedUnit.value
        lastNotificationUpdateMs = SystemClock.elapsedRealtime()
        lastNotificationFixStatus = gps.fixStatus
        runCatching {
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(gps, unit))
        }
    }

    private fun maybeUpdateNotification(gps: GpsData, unit: SpeedUnit) {
        if (!isForegroundStarted) return
        val now = SystemClock.elapsedRealtime()
        if (gps.fixStatus == lastNotificationFixStatus &&
            now - lastNotificationUpdateMs < NOTIFICATION_THROTTLE_MS
        ) return
        lastNotificationFixStatus = gps.fixStatus
        lastNotificationUpdateMs = now
        runCatching {
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(gps, unit))
        }
    }

    private fun buildNotification(gpsData: GpsData, unit: SpeedUnit): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, GpsForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_STOP_SERVICE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val locationStatus = when (gpsData.fixStatus) {
            GpsFixStatus.LOCKED -> getString(R.string.notification_gps_locked)
            GpsFixStatus.FUSED_FALLBACK -> getString(R.string.overlay_gps_fused)
            GpsFixStatus.DISABLED -> getString(R.string.overlay_gps_disabled)
            GpsFixStatus.NO_PERMISSION -> getString(R.string.overlay_gps_no_permission)
            GpsFixStatus.SEARCHING -> if (gpsData.lastUpdateElapsedRealtimeMs > 0L) {
                getString(R.string.notification_gps_stale, GpsRepository.GPS_FRESHNESS_WINDOW_MS / 1_000L)
            } else {
                getString(R.string.notification_waiting_fix)
            }
        }

        val speedStr = when {
            !gpsData.hasFix -> ""
            gpsData.speedMps == null -> " · ${getString(R.string.notification_speed_unavailable)}"
            else -> " · ${gpsData.formattedSpeedCompact(unit)}"
        }
        val altStr = gpsData.displayAltitudeMeters?.let { " · 海拔 ${gpsData.formattedAltitude()}" }.orEmpty()
        val satStr = if (gpsData.hasSatelliteInfo) {
            " · ${gpsData.satellitesUsed}/${gpsData.satellitesVisible}星"
        } else {
            ""
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hud_notification)
            .setContentTitle(getString(R.string.notification_bg_gps_title))
            .setContentText("$locationStatus$speedStr$altStr$satStr")
            .setContentIntent(openAppPendingIntent)
            .addAction(
                0,
                getString(R.string.notification_action_stop_bg_gps),
                stopPendingIntent
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .build()
    }

    companion object {
        private const val TAG = "GpsForegroundService"
        internal const val CLIENT_ID = "gps_foreground_service"
        private const val CHANNEL_ID = "gps_background_keepalive_channel"
        internal const val NOTIFICATION_ID = 1043
        private const val REQUEST_OPEN_APP = 101
        private const val REQUEST_STOP_SERVICE = 102
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        private const val NOTIFICATION_THROTTLE_MS = 1_000L

        const val ACTION_START = "com.example.gps.ACTION_START_FOREGROUND_GPS"
        const val ACTION_STOP = "com.example.gps.ACTION_STOP_FOREGROUND_GPS"
        const val ACTION_STOP_FOR_HANDOVER = "com.example.gps.ACTION_STOP_FOR_HANDOVER"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        /**
         * Live speed, altitude, and heading StateFlow exposed directly by the Foreground Service
         * for consumption by the Compose UI and Overlay layers.
         */
        val locationTelemetry: StateFlow<LocationTelemetry>
            get() = GpsRepository.locationTelemetry

        fun start(context: Context): Boolean {
            if (!GpsRepository.hasLocationPermission(context)) return false
            val intent = Intent(context, GpsForegroundService::class.java).apply {
                action = ACTION_START
            }
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "Could not start GpsForegroundService", it) }
                .getOrNull() != null
        }

        fun stop(context: Context) {
            val intent = Intent(context, GpsForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
                .onFailure {
                    runCatching { context.stopService(Intent(context, GpsForegroundService::class.java)) }
                }
        }

        /**
         * Called by [com.example.overlay.FloatingGpsService] right after it has registered its own
         * foreground location subscription, preventing duplicate notifications with zero GPS gap.
         */
        fun stopForHandover(context: Context) {
            if (!_isRunning.value) return
            val intent = Intent(context, GpsForegroundService::class.java).apply {
                action = ACTION_STOP_FOR_HANDOVER
            }
            runCatching { context.startService(intent) }
                .onFailure {
                    runCatching { context.stopService(Intent(context, GpsForegroundService::class.java)) }
                }
        }
    }
}
