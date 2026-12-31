package com.speedwidget

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast

/**
 * Invisible trampoline behind a widget tap. Android only reliably
 * lets a foreground location service start from a visible window, so
 * the tap lands here for an instant, starts or stops the service,
 * and finishes. Without the location permission it opens the app
 * instead, where the permission can be granted.
 */
class WidgetToggleActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val hasLocation = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        when {
            SpeedState.running -> SpeedService.stop(this)
            !hasLocation -> {
                Toast.makeText(
                    this,
                    "اسمح لسرعتي بالموقع الدقيق أول مرة حتى يقيس السرعة",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            else -> SpeedService.start(this)
        }
        finish()
    }
}
