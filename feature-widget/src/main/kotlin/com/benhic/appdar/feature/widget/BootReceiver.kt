package com.benhic.appdar.feature.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Restarts the widget refresh loop after device reboot or app update.
 * Only acts if at least one widget is active on the home screen.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                val mgr = AppWidgetManager.getInstance(context)
                if (NearbyAppsWidgetProvider.ALL_WIDGET_CLASSES.any { mgr.getAppWidgetIds(ComponentName(context, it)).isNotEmpty() }) {
                    WidgetUpdateScheduler.triggerNow(context)
                    WidgetUpdateScheduler.schedule(context)
                    WidgetUpdateScheduler.scheduleWatchdog(context)
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // App was updated/reinstalled — restart the loop immediately without
                // requiring any user interaction.
                val mgr = AppWidgetManager.getInstance(context)
                val hasWidgets = NearbyAppsWidgetProvider.ALL_WIDGET_CLASSES.any { cls ->
                    mgr.getAppWidgetIds(ComponentName(context, cls)).isNotEmpty()
                }
                if (hasWidgets) {
                    WidgetUpdateScheduler.triggerNow(context)
                    WidgetUpdateScheduler.scheduleWatchdog(context)
                }
            }
        }
    }
}
