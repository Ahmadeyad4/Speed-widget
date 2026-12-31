package com.speedwidget

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Foreground location service behind the widget.
 *
 * Tap mode: GPS runs continuously until the widget is tapped again
 * (or auto-stop fires). Smart mode: the service stays alive sensing
 * motion with the low-power significant-motion sensor, GPS only
 * runs while actually moving, and it goes back to sleep after
 * standing still. Location is used on the phone only, never sent
 * anywhere.
 */
class SpeedService : Service(), LocationListener {

    private lateinit var locationManager: LocationManager
    private var sensorManager: SensorManager? = null
    private var significantMotion: Sensor? = null
    private var accelerometer: Sensor? = null
    private var motionArmed = false
    private var accelListening = false
    private var accelHits = 0

    private val handler = Handler(Looper.getMainLooper())
    private var prevLocation: Location? = null
    private var displayKmh = 0f
    private var lastFixAtMs = 0L
    private var stillSinceMs = 0L
    private var wakeStartedAtMs = 0L
    private var wakeMaxKmh = 0f
    private var lastVibrateAtMs = 0L
    private var lastNotifiedText = ""

    private val triggerListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            motionArmed = false
            onMotionDetected()
        }
    }

    private val accelListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]
            val y = event.values[1]
            val z = event.values[2]
            val magnitude = sqrt(x * x + y * y + z * z)
            if (abs(magnitude - SensorManager.GRAVITY_EARTH) > 2.2f) {
                accelHits++
                if (accelHits >= 3) {
                    accelHits = 0
                    onMotionDetected()
                }
            } else if (accelHits > 0) {
                accelHits--
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val tick = object : Runnable {
        override fun run() {
            onTick()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        significantMotion = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        SpeedState.maxKmh = Prefs.tripMaxKmh(this)
        SpeedState.distanceM = Prefs.tripDistanceM(this)
        SpeedState.movingSeconds = Prefs.tripMovingSeconds(this)
        SpeedState.running = true

        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        applyMode()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        stopGpsUpdates()
        disarmMotion()
        saveTrip()
        SpeedState.resetLive()
        SpeedWidgetProvider.updateAll(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    // ---------- modes ----------

    private fun applyMode() {
        when (Prefs.runMode(this)) {
            Prefs.MODE_SMART -> {
                if (!SpeedState.gpsActive) enterSleeping() else updateSurfaces()
            }
            else -> startGps()
        }
    }

    private fun enterSleeping() {
        stopGpsUpdates()
        SpeedState.gpsActive = false
        SpeedState.sleeping = true
        SpeedState.speedKmh = 0f
        SpeedState.overLimit = false
        displayKmh = 0f
        prevLocation = null
        armMotion()
        updateSurfaces()
    }

    private fun onMotionDetected() {
        if (!SpeedState.running || SpeedState.gpsActive) return
        if (Prefs.runMode(this) != Prefs.MODE_SMART) return
        startGps()
    }

    private fun armMotion() {
        val sm = sensorManager ?: return
        val trigger = significantMotion
        if (trigger != null) {
            if (!motionArmed) {
                motionArmed = sm.requestTriggerSensor(triggerListener, trigger)
            }
        } else if (accelerometer != null && !accelListening) {
            // Fallback for phones without a significant-motion sensor:
            // low-rate accelerometer while sleeping only.
            accelListening = sm.registerListener(
                accelListener, accelerometer, SensorManager.SENSOR_DELAY_NORMAL
            )
        }
    }

    private fun disarmMotion() {
        val sm = sensorManager ?: return
        val trigger = significantMotion
        if (trigger != null && motionArmed) {
            sm.cancelTriggerSensor(triggerListener, trigger)
            motionArmed = false
        }
        if (accelListening) {
            sm.unregisterListener(accelListener)
            accelListening = false
        }
    }

    // ---------- GPS ----------

    private fun startGps() {
        disarmMotion()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        SpeedState.sleeping = false
        SpeedState.gpsActive = true
        wakeStartedAtMs = SystemClock.elapsedRealtime()
        wakeMaxKmh = 0f
        stillSinceMs = 0L
        SpeedState.gpsProviderOff = try {
            !locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        } catch (e: Exception) {
            false
        }
        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper()
            )
        } catch (e: SecurityException) {
            stopSelf()
            return
        } catch (e: IllegalArgumentException) {
            SpeedState.gpsProviderOff = true
        }
        updateSurfaces()
    }

    private fun stopGpsUpdates() {
        try {
            locationManager.removeUpdates(this)
        } catch (e: Exception) {
            // ignore
        }
    }

    override fun onLocationChanged(location: Location) {
        val nowMs = SystemClock.elapsedRealtime()
        lastFixAtMs = nowMs
        SpeedState.gpsProviderOff = false
        if (location.hasAccuracy()) SpeedState.accuracyM = location.accuracy
        if (location.hasBearing()) SpeedState.bearingDeg = location.bearing

        val prev = prevLocation
        val dtSeconds = if (prev != null) {
            (location.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1_000_000_000.0
        } else {
            0.0
        }
        val segmentM = if (prev != null) prev.distanceTo(location).toDouble() else 0.0

        val rawKmh = when {
            location.hasSpeed() -> location.speed * 3.6f
            prev != null && dtSeconds > 0.4 -> (segmentM / dtSeconds * 3.6).toFloat()
            else -> displayKmh
        }
        if (rawKmh > 320f) {
            // Impossible jump (bad fix): keep the previous reading.
            prevLocation = location
            return
        }

        // Light smoothing that still reacts fast, and a hard zero
        // when standing still so the number does not jitter at lights.
        displayKmh = when {
            rawKmh < 1.5f -> 0f
            displayKmh == 0f -> rawKmh
            rawKmh < 5f && rawKmh < displayKmh * 0.4f -> rawKmh
            else -> rawKmh * 0.65f + displayKmh * 0.35f
        }
        SpeedState.speedKmh = displayKmh
        if (displayKmh > wakeMaxKmh) wakeMaxKmh = displayKmh
        if (displayKmh > SpeedState.maxKmh) SpeedState.maxKmh = displayKmh

        val accuracyOk = !location.hasAccuracy() || location.accuracy < 60f
        if (prev != null && dtSeconds in 0.2..10.0 && accuracyOk) {
            val segmentSpeedMs = segmentM / dtSeconds
            if (segmentSpeedMs < 70.0 && rawKmh > 3f) {
                SpeedState.distanceM += segmentM.toFloat()
            }
            if (displayKmh > 3f) {
                SpeedState.movingSeconds += dtSeconds.toFloat()
            }
        }
        prevLocation = location

        checkOverspeed(nowMs)
        saveTrip()
        updateSurfaces()
    }

    override fun onProviderEnabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER) {
            SpeedState.gpsProviderOff = false
            updateSurfaces()
        }
    }

    override fun onProviderDisabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER) {
            SpeedState.gpsProviderOff = true
            SpeedState.speedKmh = 0f
            displayKmh = 0f
            updateSurfaces()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    private fun checkOverspeed(nowMs: Long) {
        val over = Prefs.overspeedOn(this) &&
            displayKmh > Prefs.overspeedLimit(this)
        SpeedState.overLimit = over
        if (!over) return
        if (!Prefs.overspeedVibrate(this)) return
        // Cooldown so it buzzes once, then at most every 15 seconds
        // while still over the limit.
        if (nowMs - lastVibrateAtMs < 15_000L) return
        lastVibrateAtMs = nowMs
        vibrateOnce()
    }

    private fun vibrateOnce() {
        try {
            val vibrator: Vibrator? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                        ?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(
                    VibrationEffect.createOneShot(350L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(350L)
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    // ---------- once-a-second housekeeping ----------

    private fun onTick() {
        if (!SpeedState.gpsActive) return
        val nowMs = SystemClock.elapsedRealtime()

        // No fix for a while (tunnel, indoors): fall back to zero
        // instead of freezing on the last speed.
        if (lastFixAtMs > 0L && nowMs - lastFixAtMs > 12_000L && displayKmh != 0f) {
            displayKmh = 0f
            SpeedState.speedKmh = 0f
            SpeedState.overLimit = false
            updateSurfaces()
        }

        if (displayKmh >= 2f) {
            stillSinceMs = 0L
            return
        }
        if (stillSinceMs == 0L) {
            stillSinceMs = nowMs
            return
        }
        val stillMs = nowMs - stillSinceMs
        val smart = Prefs.runMode(this) == Prefs.MODE_SMART
        if (smart) {
            val limitMinutes = if (Prefs.autoStopOn(this)) {
                Prefs.autoStopMinutes(this)
            } else {
                3
            }
            val neverMoved = wakeMaxKmh < 8f && nowMs - wakeStartedAtMs > 90_000L
            if (stillMs >= limitMinutes * 60_000L || neverMoved) {
                enterSleeping()
            }
        } else if (Prefs.autoStopOn(this) &&
            stillMs >= Prefs.autoStopMinutes(this) * 60_000L
        ) {
            stopSelf()
        }
    }

    private fun saveTrip() {
        Prefs.saveTrip(
            this,
            SpeedState.distanceM,
            SpeedState.maxKmh,
            SpeedState.movingSeconds
        )
    }

    // ---------- notification ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID, "قياس السرعة", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "يبين أن سرعتي يقيس السرعة أثناء القيادة"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun notificationText(): String = when {
        SpeedState.gpsProviderOff -> "GPS مطفي من إعدادات الهاتف"
        SpeedState.sleeping -> "يتحسس الحركة، GPS يشتغل من تتحرك السيارة"
        SpeedState.gpsActive -> "السرعة الآن ${SpeedState.speedKmh.toInt()} كم/ساعة"
        else -> "جاهز للقياس"
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 10,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 11,
            Intent(this, SpeedService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_stat_speed)
            .setContentTitle("سرعتي")
            .setContentText(notificationText())
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "إيقاف", stopIntent)
            .build()
    }

    private fun updateSurfaces() {
        SpeedWidgetProvider.updateAll(this)
        val text = notificationText()
        if (text != lastNotifiedText) {
            lastNotifiedText = text
            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    companion object {
        private const val CHANNEL_ID = "speed"
        private const val NOTIFICATION_ID = 42
        const val ACTION_STOP = "com.speedwidget.STOP"

        fun start(context: Context) {
            val intent = Intent(context, SpeedService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SpeedService::class.java))
        }
    }
}
