package com.speedwidget

import android.content.Context
import android.content.SharedPreferences

/**
 * Every user setting in one place. Each feature has its own key and
 * its own switch in the settings screen; turning one off never
 * touches another. Trip totals live here too so they survive the
 * service stopping.
 */
object Prefs {

    const val STYLE_NUMBER = 1
    const val STYLE_GAUGE = 2
    const val STYLE_TRANSPARENT = 3

    const val MODE_TAP = 1
    const val MODE_SMART = 2

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences("speedwidget_settings", Context.MODE_PRIVATE)

    // Widget look
    fun style(context: Context): Int = prefs(context).getInt("style", STYLE_NUMBER)
    fun setStyle(context: Context, value: Int) =
        prefs(context).edit().putInt("style", value).apply()

    /** Transparent style text: true = light text, false = dark text. */
    fun transparentLightText(context: Context): Boolean =
        prefs(context).getBoolean("transparent_light_text", true)
    fun setTransparentLightText(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("transparent_light_text", value).apply()

    // Run mode: tap to start/stop, or always-on motion sensing.
    fun runMode(context: Context): Int = prefs(context).getInt("run_mode", MODE_TAP)
    fun setRunMode(context: Context, value: Int) =
        prefs(context).edit().putInt("run_mode", value).apply()

    // Overspeed alert
    fun overspeedOn(context: Context): Boolean =
        prefs(context).getBoolean("overspeed_on", true)
    fun setOverspeedOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("overspeed_on", value).apply()

    fun overspeedLimit(context: Context): Int =
        prefs(context).getInt("overspeed_limit", 100).coerceIn(60, 160)
    fun setOverspeedLimit(context: Context, value: Int) =
        prefs(context).edit().putInt("overspeed_limit", value.coerceIn(60, 160)).apply()

    fun overspeedVibrate(context: Context): Boolean =
        prefs(context).getBoolean("overspeed_vibrate", true)
    fun setOverspeedVibrate(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("overspeed_vibrate", value).apply()

    // Trip stats shown in medium/large widget sizes
    fun tripStatsOn(context: Context): Boolean =
        prefs(context).getBoolean("trip_stats_on", true)
    fun setTripStatsOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("trip_stats_on", value).apply()

    // Auto-stop after standing still
    fun autoStopOn(context: Context): Boolean =
        prefs(context).getBoolean("auto_stop_on", true)
    fun setAutoStopOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("auto_stop_on", value).apply()

    fun autoStopMinutes(context: Context): Int =
        prefs(context).getInt("auto_stop_minutes", 5).coerceIn(1, 30)
    fun setAutoStopMinutes(context: Context, value: Int) =
        prefs(context).edit().putInt("auto_stop_minutes", value.coerceIn(1, 30)).apply()

    // Fullscreen gauge / HUD
    fun keepScreenOn(context: Context): Boolean =
        prefs(context).getBoolean("keep_screen_on", true)
    fun setKeepScreenOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("keep_screen_on", value).apply()

    // Master switch for the whole details block in the widget
    // (trip stats, compass, GPS accuracy). Default on so existing
    // installs look unchanged; turning it off hides the block at
    // every size without touching the individual switches below,
    // and the status line ("tap to start") is not details, so it
    // stays either way.
    fun widgetDetailsOn(context: Context): Boolean =
        prefs(context).getBoolean("widget_details_on", true)
    fun setWidgetDetailsOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("widget_details_on", value).apply()

    // Small print in the widget
    fun compassOn(context: Context): Boolean =
        prefs(context).getBoolean("compass_on", true)
    fun setCompassOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("compass_on", value).apply()

    fun gpsAccuracyOn(context: Context): Boolean =
        prefs(context).getBoolean("gps_accuracy_on", true)
    fun setGpsAccuracyOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("gps_accuracy_on", value).apply()

    // Updates
    fun autoUpdateCheck(context: Context): Boolean =
        prefs(context).getBoolean("auto_update_check", true)
    fun setAutoUpdateCheck(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("auto_update_check", value).apply()

    // Trip totals (persisted; reset only from the settings button)
    fun tripDistanceM(context: Context): Float =
        prefs(context).getFloat("trip_distance_m", 0f)
    fun tripMaxKmh(context: Context): Float =
        prefs(context).getFloat("trip_max_kmh", 0f)
    fun tripMovingSeconds(context: Context): Float =
        prefs(context).getFloat("trip_moving_seconds", 0f)

    fun saveTrip(context: Context, distanceM: Float, maxKmh: Float, movingSeconds: Float) {
        prefs(context).edit()
            .putFloat("trip_distance_m", distanceM)
            .putFloat("trip_max_kmh", maxKmh)
            .putFloat("trip_moving_seconds", movingSeconds)
            .apply()
    }

    fun resetTrip(context: Context) = saveTrip(context, 0f, 0f, 0f)
}

/**
 * Live state shared by the service, the widget and the app screens.
 * Plain volatile fields: the service writes about once a second,
 * screens poll while visible.
 */
object SpeedState {
    @Volatile var running: Boolean = false      // service alive at all
    @Volatile var gpsActive: Boolean = false    // GPS updates requested
    @Volatile var sleeping: Boolean = false     // smart mode, sensing motion, GPS off
    @Volatile var gpsProviderOff: Boolean = false
    @Volatile var speedKmh: Float = 0f
    @Volatile var bearingDeg: Float = -1f       // -1 = unknown
    @Volatile var accuracyM: Float = -1f        // -1 = unknown
    @Volatile var overLimit: Boolean = false
    @Volatile var maxKmh: Float = 0f
    @Volatile var distanceM: Float = 0f
    @Volatile var movingSeconds: Float = 0f

    val averageKmh: Float
        get() = if (movingSeconds > 5f) distanceM / movingSeconds * 3.6f else 0f

    fun resetLive() {
        running = false
        gpsActive = false
        sleeping = false
        gpsProviderOff = false
        speedKmh = 0f
        bearingDeg = -1f
        accuracyM = -1f
        overLimit = false
    }
}
