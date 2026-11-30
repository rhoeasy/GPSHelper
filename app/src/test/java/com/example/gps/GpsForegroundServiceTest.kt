package com.example.gps

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.example.MainActivity
import com.example.overlay.FloatingGpsService
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import java.lang.reflect.Proxy
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GpsForegroundServiceTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val location = shadowOf(app.getSystemService(LocationManager::class.java))
    private val mainLooper get() = shadowOf(Looper.getMainLooper())
    private var controller: ServiceController<GpsForegroundService>? = null
    private var overlayController: ServiceController<FloatingGpsService>? = null

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        ShadowSettings.setCanDrawOverlays(true)
        location.setLocationEnabled(true)
        location.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        location.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        GpsRepository.setBackgroundGpsKeepAlive(app, true)
    }

    @After
    fun tearDown() {
        FusedLocationTracker.clientFactory = { ctx -> LocationServices.getFusedLocationProviderClient(ctx) }
        overlayController?.destroy()
        overlayController = null
        controller?.destroy()
        controller = null
        GpsRepository.stopTracking("visible_activity")
    }

    @Test
    fun boundForegroundServiceKeepsGpsUpdatesAliveAfterActivityMovesToBackground() {
        GpsRepository.startTracking(app, "visible_activity")
        publishFix(speed = 5f, altitude = 110.0)
        assertTrue(GpsRepository.gpsData.value.hasFix)

        val service = createService()
        assertEquals(Service.START_STICKY, call(service, GpsForegroundService.ACTION_START))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, service.foregroundServiceType)
        assertTrue(GpsForegroundService.isRunning.value)
        assertTrue(service.isForegroundActive)

        val binder = service.onBind(Intent(app, GpsForegroundService::class.java)) as GpsForegroundService.LocalBinder
        assertSame(service, binder.getService())
        binder.getService().ensureLocationUpdatesActive()

        // Activity leaves foreground and stops its own listener; foreground service keeps GPS alive.
        GpsRepository.stopTracking("visible_activity")
        publishFix(speed = 10f, altitude = 114.0)
        assertTrue(service.gpsData.value.hasFix)
        assertEquals(GpsFixStatus.LOCKED, service.gpsData.value.fixStatus)
        assertEquals("36.0", service.gpsData.value.formattedSpeedValue(SpeedUnit.KMH))
        assertEquals(114.0, requireNotNull(service.gpsData.value.altitudeMeters), 0.01)
        assertTrue(requireNotNull(service.gpsData.value.displayAltitudeMeters) in 110.0..114.0)

        val notification = shadowOf(app.getSystemService(NotificationManager::class.java))
            .allNotifications.single()
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(text.contains("GPS 已定位"))
        assertTrue(text.contains("36 km/h"))
    }

    @Test
    fun stopActionStopsForegroundServiceAndUnsubscribesGps() {
        val service = createService()
        assertEquals(Service.START_STICKY, call(service, GpsForegroundService.ACTION_START))
        publishFix(speed = 8f, altitude = 120.0)
        assertTrue(GpsRepository.gpsData.value.hasFix)

        assertEquals(Service.START_NOT_STICKY, call(service, GpsForegroundService.ACTION_STOP))
        assertFalse(GpsForegroundService.isRunning.value)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(GpsRepository.gpsData.value.hasFix)
    }

    @Test
    fun taskRemovalImmediatelyRenewsDroppedGpsSubscription() {
        val service = createService()
        assertEquals(Service.START_STICKY, call(service, GpsForegroundService.ACTION_START))
        publishFix(speed = 6f, altitude = 100.0)

        val manager = app.getSystemService(LocationManager::class.java)
        location.getLocationUpdateListeners(LocationManager.GPS_PROVIDER).forEach(manager::removeUpdates)
        assertTrue(location.getLocationUpdateListeners(LocationManager.GPS_PROVIDER).isEmpty())

        service.onTaskRemoved(Intent(app, MainActivity::class.java))
        assertTrue(location.getLocationUpdateListeners(LocationManager.GPS_PROVIDER).isNotEmpty())
        publishFix(speed = 12f, altitude = 130.0)
        assertEquals("43.2", GpsRepository.gpsData.value.formattedSpeedValue(SpeedUnit.KMH))
    }

    @Test
    fun stickyRestartRespectsBackgroundKeepAlivePreference() {
        GpsRepository.setBackgroundGpsKeepAlive(app, true)
        val restored = createService()
        assertEquals(Service.START_STICKY, restored.onStartCommand(null, 0, 1))
        assertTrue(GpsForegroundService.isRunning.value)
        controller?.destroy()
        controller = null

        GpsRepository.setBackgroundGpsKeepAlive(app, false)
        val disabled = createService()
        assertEquals(Service.START_NOT_STICKY, disabled.onStartCommand(null, 0, 2))
        assertFalse(GpsForegroundService.isRunning.value)
        assertTrue(shadowOf(disabled).isStoppedBySelf)
    }

    @Test
    fun seamlessHandoverToFloatingOverlayKeepsGpsFixUninterrupted() {
        val bgService = createService()
        assertEquals(Service.START_STICKY, call(bgService, GpsForegroundService.ACTION_START))
        publishFix(speed = 5f, altitude = 100.0)
        assertTrue(GpsRepository.gpsData.value.hasFix)

        val overlayService = Robolectric.buildService(FloatingGpsService::class.java).create().also {
            overlayController = it
        }.get()
        assertEquals(
            Service.START_STICKY,
            overlayService.onStartCommand(
                Intent(app, FloatingGpsService::class.java).setAction(FloatingGpsService.ACTION_START),
                0,
                1
            )
        )
        // Deliver the handover stop intent to GpsForegroundService; GPS stays locked under FloatingGpsService.
        assertEquals(Service.START_NOT_STICKY, call(bgService, GpsForegroundService.ACTION_STOP_FOR_HANDOVER))
        assertFalse(GpsForegroundService.isRunning.value)
        assertTrue(GpsRepository.isOverlayRunning.value)

        publishFix(speed = 9f, altitude = 125.0)
        assertEquals(GpsFixStatus.LOCKED, GpsRepository.gpsData.value.fixStatus)
        assertEquals("32.4", GpsRepository.gpsData.value.formattedSpeedValue(SpeedUnit.KMH))
    }

    @Test
    fun fusedLocationProviderClientPublishesSpeedAltitudeAndHeadingViaStateFlow() {
        var capturedRequest: LocationRequest? = null
        var capturedCallback: LocationCallback? = null
        var removedCallback: LocationCallback? = null

        val fakeFusedClient = Proxy.newProxyInstance(
            FusedLocationProviderClient::class.java.classLoader,
            arrayOf(FusedLocationProviderClient::class.java)
        ) { _, method, args ->
            when (method.name) {
                "requestLocationUpdates" -> {
                    if (args != null && args.size == 3 && args[0] is LocationRequest && args[1] is LocationCallback) {
                        capturedRequest = args[0] as LocationRequest
                        capturedCallback = args[1] as LocationCallback
                    }
                    Tasks.forResult<Void>(null)
                }
                "getLastLocation" -> Tasks.forResult<Location?>(null)
                "removeLocationUpdates" -> {
                    if (args != null && args.isNotEmpty() && args[0] is LocationCallback) {
                        removedCallback = args[0] as LocationCallback
                    }
                    Tasks.forResult<Void>(null)
                }
                else -> null
            }
        } as FusedLocationProviderClient

        FusedLocationTracker.clientFactory = { fakeFusedClient }

        val service = createService()
        assertEquals(Service.START_STICKY, call(service, GpsForegroundService.ACTION_START))
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, requireNotNull(capturedRequest).priority)
        val callback = requireNotNull(capturedCallback)

        mainLooper.idleFor(Duration.ofSeconds(1))
        val fusedFix = Location("fused").apply {
            latitude = 31.2304
            longitude = 121.4737
            speed = 15f
            altitude = 215.5
            verticalAccuracyMeters = 5f
            bearing = 128.5f
            accuracy = 4.5f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        callback.onLocationResult(LocationResult.create(listOf(fusedFix)))
        mainLooper.idle()

        val telemetry = GpsForegroundService.locationTelemetry.value
        assertTrue(telemetry.hasFix)
        assertEquals(15f, requireNotNull(telemetry.speedMps), 0.01f)
        assertEquals(215.5, requireNotNull(telemetry.altitudeMeters), 0.5)
        assertEquals(128.5f, requireNotNull(telemetry.headingDegrees), 0.01f)
        assertEquals("54.0", service.gpsData.value.formattedSpeedValue(SpeedUnit.KMH))
        assertEquals(128.5f, requireNotNull(service.gpsData.value.bearingDegrees), 0.01f)

        assertEquals(Service.START_NOT_STICKY, call(service, GpsForegroundService.ACTION_STOP))
        assertSame(callback, removedCallback)
        assertFalse(GpsForegroundService.locationTelemetry.value.hasFix)
    }

    private fun createService(): GpsForegroundService =
        Robolectric.buildService(GpsForegroundService::class.java).create().also {
            controller = it
        }.get()

    private fun call(service: GpsForegroundService, action: String): Int =
        service.onStartCommand(Intent(app, GpsForegroundService::class.java).setAction(action), 0, 1)

    private fun publishFix(speed: Float?, altitude: Double, provider: String = LocationManager.GPS_PROVIDER) {
        mainLooper.idleFor(Duration.ofSeconds(1))
        location.simulateLocation(Location(provider).apply {
            latitude = 31.23
            longitude = 121.47
            accuracy = 4f
            verticalAccuracyMeters = 6f
            this.altitude = altitude
            if (speed != null) this.speed = speed
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        mainLooper.idle()
    }
}
