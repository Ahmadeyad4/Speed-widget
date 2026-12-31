package com.speedwidget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.widget.RemoteViews

/**
 * Home-screen widget. A tap toggles measuring (through the invisible
 * WidgetToggleActivity), the gear corner opens the app settings, and
 * every resize redraws the bitmap at the new real size.
 */
class SpeedWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) updateWidget(context, appWidgetManager, id)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?
    ) {
        updateWidget(context, appWidgetManager, appWidgetId)
    }

    companion object {

        fun updateAll(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, SpeedWidgetProvider::class.java)
                )
                for (id in ids) updateWidget(context, manager, id)
            } catch (e: Exception) {
                // Never let a widget refresh crash the caller (the
                // service calls this every second while measuring).
            }
        }

        private fun updateWidget(
            context: Context,
            manager: AppWidgetManager,
            widgetId: Int
        ) {
            try {
                updateWidgetInner(context, manager, widgetId)
            } catch (e: Exception) {
                // A thrown exception here leaves the launcher with an
                // empty "couldn't add widget" placeholder, so fall
                // back to the bare layout (still tappable) and never
                // rethrow.
                try {
                    val views = RemoteViews(context.packageName, R.layout.widget_layout)
                    views.setOnClickPendingIntent(
                        R.id.widget_image, togglePending(context)
                    )
                    views.setOnClickPendingIntent(
                        R.id.widget_settings, settingsPending(context)
                    )
                    manager.updateAppWidget(widgetId, views)
                } catch (ignored: Exception) {
                }
            }
        }

        private fun togglePending(context: Context): PendingIntent {
            val toggleIntent = Intent(context, WidgetToggleActivity::class.java)
            return PendingIntent.getActivity(
                context, 1, toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun settingsPending(context: Context): PendingIntent {
            val settingsIntent = Intent(context, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context, 2, settingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun updateWidgetInner(
            context: Context,
            manager: AppWidgetManager,
            widgetId: Int
        ) {
            val options = manager.getAppWidgetOptions(widgetId)
            val portrait =
                context.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
            // Portrait size is minWidth x maxHeight, landscape the
            // other pair, per the AppWidgetOptions contract.
            // Options can be present but zero before the launcher
            // has measured the widget; fall back to a sane size
            // (the next options change redraws at the real size).
            val widthDp = (if (portrait) {
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
            } else {
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 250)
            }).takeIf { it > 0 } ?: 250
            val heightDp = (if (portrait) {
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 110)
            } else {
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            }).takeIf { it > 0 } ?: 110
            val density = context.resources.displayMetrics.density
            val bitmap = WidgetRenderer.render(
                context,
                (widthDp * density).toInt(),
                (heightDp * density).toInt()
            )
            val views = RemoteViews(context.packageName, R.layout.widget_layout)
            views.setImageViewBitmap(R.id.widget_image, bitmap)

            val togglePending = togglePending(context)
            views.setOnClickPendingIntent(R.id.widget_root, togglePending)
            views.setOnClickPendingIntent(R.id.widget_image, togglePending)
            views.setOnClickPendingIntent(
                R.id.widget_settings, settingsPending(context)
            )

            manager.updateAppWidget(widgetId, views)
        }
    }
}
