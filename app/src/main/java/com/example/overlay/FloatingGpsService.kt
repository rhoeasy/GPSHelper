package com.example.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.alert.SafetyAlertMonitor
import com.example.ble.HeartRateRepository
import com.example.ble.HeartRateState
import com.example.gps.FusedLocationTracker
import com.example.gps.GpsData
import com.example.gps.GpsFixStatus
import com.example.gps.GpsForegroundService
import com.example.gps.GpsRepository
import com.example.gps.SafetyAlertConfig
import com.example.sensor.MotionSensorManager
import com.example.track.RecordingSnapshot
import com.example.track.TrackFormatters
import com.example.track.TrackRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/**
 * Unified Foreground Location Service powering:
 * 1. The draggable Jetpack Compose [OverlayWindow] (`TYPE_APPLICATION_OVERLAY`), and/or
 * 2. Background GPS + IMU during active track recording.
 *
 * The service stays alive while either mode is active and cleanly stops itself when both end.
 */
class FloatingGpsService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var notificationManager: NotificationManager? = null
    private var overlayController: OverlayWindowController? = null
    private var overlayAttachRetry: Job? = null
    private var telemetryJob: Job? = null
    private var locationWatchdog: Job? = null
    private var fusedLocationTracker: FusedLocationTracker? = null
    private var lastNotificationUpdateMs = 0L
    private var lastNotificationFixStatus: GpsFixStatus? = null

    private var isForegroundStarted = false
    private var isRecordingKeepAlive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        GpsRepository.ensurePrefsLoaded(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_RESUME_INTERRUPTED_OVERLAY) {
            // Only restore an overlay that was active. A killed process has no in-memory recording to resume.
            val session = overlaySessionPrefs(this)
            val restore = session.getBoolean(KEY_RESTORE_OVERLAY, false) &&
                (intent == null || session.getBoolean(KEY_RESTORE_PENDING, false))
            Log.i(TAG, "Overlay recovery requested; restore overlay=$restore")
            if (restore) return showOverlay(reportFailure = false)
            if (overlayController != null || overlayAttachRetry != null || isRecordingKeepAlive) return START_STICKY
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP, ACTION_HIDE_OVERLAY -> {
                clearOverlaySession(this)
                detachOverlay()
                if (!isRecordingKeepAlive) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                refreshNotificationNow()
                return START_STICKY
            }

            ACTION_STOP_RECORDING_KEEPALIVE -> {
                isRecordingKeepAlive = false
                if (overlayController == null && overlayAttachRetry == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                refreshNotificationNow()
                return START_STICKY
            }

            ACTION_START_RECORDING_KEEPALIVE -> {
                if (!GpsRepository.hasLocationPermission(this)) {
                    if (overlayController == null) stopSelf()
                    return START_NOT_STICKY
                }
                isRecordingKeepAlive = true
                if (!ensureForegroundAndSensors()) {
                    isRecordingKeepAlive = false
                    stopSelf()
                    return START_NOT_STICKY
                }
                refreshNotificationNow()
                return START_STICKY
            }

            ACTION_START -> return showOverlay(reportFailure = true)
            else -> {
                if (overlayController != null || overlayAttachRetry != null || isRecordingKeepAlive) return START_STICKY
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun showOverlay(reportFailure: Boolean, allowAttachRetry: Boolean = !reportFailure): Int {
        if (!Settings.canDrawOverlays(this) || !GpsRepository.hasLocationPermission(this)) {
            Log.w(TAG, "Cannot show overlay: missing overlay or location permission")
            return overlayStartFailed(reportFailure)
        }
        if (!ensureForegroundAndSensors()) return overlayStartFailed(reportFailure)
        if (overlayController == null) {
            val controller = OverlayWindowController(
                context = this,
                gForceFlow = MotionSensorManager.gForceData,
                gpsFlow = GpsRepository.gpsData,
                telemetryFlow = GpsForegroundService.locationTelemetry,
                speedUnitFlow = GpsRepository.speedUnit,
                heartRateFlow = HeartRateRepository.heartRateState,
                overlayConfigFlow = GpsRepository.overlayConfig,
                safetyAlertConfigFlow = GpsRepository.safetyAlertConfig,
                themeModeFlow = GpsRepository.themeMode,
                themePaletteFlow = GpsRepository.themePalette
            )
            if (!controller.attach()) {
                if (!allowAttachRetry) return overlayStartFailed(reportFailure)
                if (overlayAttachRetry == null) {
                    overlayAttachRetry = serviceScope.launch {
                        delay(2_000L)
                        overlayAttachRetry = null
                        if (overlaySessionPrefs(this@FloatingGpsService).getBoolean(KEY_RESTORE_OVERLAY, false)) {
                            showOverlay(reportFailure = false, allowAttachRetry = false)
                        }
                    }
                }
                return START_STICKY
            }
            overlayAttachRetry?.cancel()
            overlayAttachRetry = null
            overlayController = controller
            overlaySessionPrefs(this).edit().putBoolean(KEY_RESTORE_OVERLAY, true).remove(KEY_RESTORE_PENDING).apply()
            GpsRepository.setOverlayRunning(true)
            Log.i(TAG, "Overlay attached to foreground location service")
        }
        refreshNotificationNow()
        return START_STICKY
    }

    private fun overlayStartFailed(reportFailure: Boolean): Int {
        if (reportFailure) {
            clearOverlaySession(this)
        } else {
            // Android can reject a background start even though the previous overlay session was valid.
            overlaySessionPrefs(this).edit().putBoolean(KEY_RESTORE_PENDING, true).apply()
        }
        detachOverlay()
        if (reportFailure) Toast.makeText(this, R.string.toast_overlay_start_failed, Toast.LENGTH_LONG).show()
        if (isRecordingKeepAlive) return START_STICKY
        stopSelf()
        return START_NOT_STICKY
    }

    private fun ensureForegroundAndSensors(): Boolean {
        if (!isForegroundStarted) {
            val initialNotification = buildNotification(
                gpsData = GpsRepository.gpsData.value,
                recording = TrackRecorder.snapshot.value
            )
            try {
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIFICATION_ID, initialNotification, fgsType)
                isForegroundStarted = true
                Log.i(TAG, "Foreground location service started")
            } catch (se: SecurityException) {
                Log.e(TAG, "SecurityException starting foreground location service", se)
                return false
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enter foreground state", e)
                return false
            }
        }

        // Pass the live foreground Service context (not applicationContext) so LocationManager
        // and FusedLocationProviderClient attribute active high-accuracy GPS subscriptions directly
        // to this location FGS.
        GpsRepository.startTracking(this, CLIENT_ID)
        if (fusedLocationTracker == null) {
            fusedLocationTracker = FusedLocationTracker(this) { location ->
                GpsRepository.onFusedLocationUpdate(location)
            }
        }
        fusedLocationTracker?.start()
        // Seamlessly take over foreground location ownership so we never show duplicate notifications.
        GpsForegroundService.stopForHandover(this)
        if (locationWatchdog == null) {
            locationWatchdog = serviceScope.launch {
                while (isActive) {
                    delay(5_000L)
                    GpsRepository.recoverForegroundTracking(this@FloatingGpsService, CLIENT_ID)
                }
            }
        }
        MotionSensorManager.startListening(applicationContext, CLIENT_ID)
        startTelemetryObserverIfNeeded()
        return true
    }

    private fun detachOverlay() {
        overlayAttachRetry?.cancel()
        overlayAttachRetry = null
        overlayController?.detach()
        overlayController = null
        GpsRepository.setOverlayRunning(false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        MotionSensorManager.refreshDisplayRotation(this)
        overlayController?.onConfigurationChanged()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (overlayController != null || isRecordingKeepAlive) {
            Log.i(TAG, "App task removed while foreground location service is active; keeping GPS subscribed")
            GpsRepository.recoverForegroundTracking(this, CLIENT_ID, force = true)
            fusedLocationTracker?.renew()
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "Foreground location service destroyed")
        serviceScope.cancel()
        fusedLocationTracker?.stop()
        fusedLocationTracker = null
        detachOverlay()
        isRecordingKeepAlive = false
        isForegroundStarted = false
        GpsRepository.stopTracking(CLIENT_ID)
        MotionSensorManager.stopListening(CLIENT_ID)
        super.onDestroy()
    }

    private data class ServiceTelemetryBundle(
        val gps: GpsData,
        val hr: HeartRateState,
        val alertCfg: SafetyAlertConfig,
        val recording: RecordingSnapshot
    )

    private fun startTelemetryObserverIfNeeded() {
        if (telemetryJob != null) return
        telemetryJob = serviceScope.launch {
            combine(
                GpsRepository.gpsData,
                HeartRateRepository.heartRateState,
                GpsRepository.safetyAlertConfig,
                TrackRecorder.snapshot
            ) { gps, hr, alertCfg, recording ->
                ServiceTelemetryBundle(gps, hr, alertCfg, recording)
            }.collect { bundle ->
                val alertState = SafetyAlertMonitor.evaluate(bundle.gps, bundle.hr, bundle.alertCfg)
                SafetyAlertMonitor.maybeVibrate(applicationContext, alertState, bundle.alertCfg)
                maybeUpdateNotification(bundle.gps, bundle.recording)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun refreshNotificationNow() {
        if (!isForegroundStarted) return
        lastNotificationUpdateMs = SystemClock.elapsedRealtime()
        val gps = GpsRepository.gpsData.value
        lastNotificationFixStatus = gps.fixStatus
        runCatching {
            notificationManager?.notify(
                NOTIFICATION_ID,
                buildNotification(
                    gpsData = gps,
                    recording = TrackRecorder.snapshot.value
                )
            )
        }
    }

    private fun maybeUpdateNotification(
        gps: GpsData,
        recording: RecordingSnapshot
    ) {
        val now = SystemClock.elapsedRealtime()
        if (gps.fixStatus == lastNotificationFixStatus &&
            now - lastNotificationUpdateMs < NOTIFICATION_THROTTLE_MS
        ) return
        lastNotificationFixStatus = gps.fixStatus
        lastNotificationUpdateMs = now
        runCatching {
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(gps, recording))
        }
    }

    private fun buildNotification(
        gpsData: GpsData,
        recording: RecordingSnapshot
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val hasOverlay = overlayController != null
        val isRecording = isRecordingKeepAlive || recording.isActive

        val title = when {
            hasOverlay && isRecording -> getString(R.string.notification_title_both)
            isRecording -> getString(R.string.notification_title_recording)
            else -> getString(R.string.notification_title)
        }

        val locationStatus = when (gpsData.fixStatus) {
            GpsFixStatus.LOCKED -> getString(R.string.notification_gps_locked)
            GpsFixStatus.FUSED_FALLBACK -> getString(R.string.overlay_gps_fused)
            GpsFixStatus.DISABLED -> getString(R.string.overlay_gps_disabled)
            GpsFixStatus.NO_PERMISSION -> getString(R.string.overlay_gps_no_permission)
            GpsFixStatus.SEARCHING -> if (gpsData.lastUpdateElapsedRealtimeMs > 0L) {
                getString(R.string.notification_gps_stale, GpsRepository.GPS_FRESHNESS_WINDOW_MS / 1_000L)
            } else getString(R.string.notification_waiting_fix)
        }
        val altStr = gpsData.displayAltitudeMeters?.let { " · 海拔 ${gpsData.formattedAltitude()}" }.orEmpty()

        val contentText = if (isRecording) {
            val dist = TrackFormatters.formatDistance(recording.distanceMeters)
            val dur = TrackFormatters.formatDuration(recording.elapsedMs)
            "${recording.mode.labelZh} $dist · $dur · $locationStatus$altStr"
        } else {
            val speed = when {
                !gpsData.hasFix -> ""
                gpsData.speedMps == null -> " · ${getString(R.string.notification_speed_unavailable)}"
                else -> " · ${gpsData.formattedSpeedCompact(GpsRepository.speedUnit.value)}"
            }
            "$locationStatus$speed$altStr"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hud_notification)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .build()
    }

    companion object {
        private const val TAG = "FloatingGpsService"
        private const val CLIENT_ID = "floating_gps_service"
        private const val CHANNEL_ID = "gps_overlay_hud_channel"
        private const val NOTIFICATION_ID = 1042
        private const val NOTIFICATION_THROTTLE_MS = 1_000L
        private const val KEY_RESTORE_OVERLAY = "restore_overlay"
        private const val KEY_RESTORE_PENDING = "restore_pending"
        private fun overlaySessionPrefs(context: Context) =
            context.getSharedPreferences("gps_overlay_session", Context.MODE_PRIVATE)

        const val ACTION_START = "com.example.overlay.ACTION_START"
        private const val ACTION_RESUME_INTERRUPTED_OVERLAY = "com.example.overlay.ACTION_RESUME_INTERRUPTED_OVERLAY"
        const val ACTION_STOP = "com.example.overlay.ACTION_STOP"
        const val ACTION_HIDE_OVERLAY = "com.example.overlay.ACTION_HIDE_OVERLAY"
        const val ACTION_START_RECORDING_KEEPALIVE = "com.example.overlay.ACTION_START_RECORDING_KEEPALIVE"
        const val ACTION_STOP_RECORDING_KEEPALIVE = "com.example.overlay.ACTION_STOP_RECORDING_KEEPALIVE"

        fun start(context: Context): Boolean = requestStart(context, ACTION_START)

        fun resumeInterruptedOverlay(context: Context): Boolean {
            val session = overlaySessionPrefs(context)
            if (!session.getBoolean(KEY_RESTORE_OVERLAY, false) || !session.getBoolean(KEY_RESTORE_PENDING, false)) {
                return false
            }
            if (GpsRepository.isOverlayRunning.value || !Settings.canDrawOverlays(context) ||
                !GpsRepository.hasLocationPermission(context)
            ) return false
            return requestStart(context, ACTION_RESUME_INTERRUPTED_OVERLAY)
        }

        private fun requestStart(context: Context, action: String): Boolean {
            val intent = Intent(context, FloatingGpsService::class.java).apply {
                this.action = action
            }
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "Could not request foreground overlay", it) }
                .getOrNull() != null
        }

        private fun clearOverlaySession(context: Context) {
            overlaySessionPrefs(context).edit().remove(KEY_RESTORE_OVERLAY).remove(KEY_RESTORE_PENDING).apply()
        }

        fun stop(context: Context) {
            clearOverlaySession(context)
            val intent = Intent(context, FloatingGpsService::class.java).apply {
                action = ACTION_HIDE_OVERLAY
            }
            runCatching { context.startService(intent) }
                .onFailure { Log.w(TAG, "Could not send hide-overlay command", it) }
        }

        fun startRecordingKeepAlive(context: Context) {
            if (!GpsRepository.hasLocationPermission(context)) return
            val intent = Intent(context, FloatingGpsService::class.java).apply {
                action = ACTION_START_RECORDING_KEEPALIVE
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stopRecordingKeepAlive(context: Context) {
            val intent = Intent(context, FloatingGpsService::class.java).apply {
                action = ACTION_STOP_RECORDING_KEEPALIVE
            }
            runCatching { context.startService(intent) }
        }
    }
}
