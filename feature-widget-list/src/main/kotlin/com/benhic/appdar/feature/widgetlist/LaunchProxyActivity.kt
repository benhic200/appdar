package com.benhic.appdar.feature.widgetlist

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.benhic.appdar.feature.widgetlist.di.WidgetListEntryPoint
import dagger.hilt.android.EntryPointAccessors

/**
 * All widget app clicks use an explicit activity PendingIntent. Collection rows
 * supply only a package name via their mutable, component-bound template.
 */
object WidgetLaunchIntents {
    private const val ACTION_OPEN = "com.benhic.appdar.action.OPEN_WIDGET_APP"

    private fun base(context: Context, widgetId: Int, target: String): Intent =
        Intent(context, LaunchProxyActivity::class.java).apply {
            action = ACTION_OPEN
            data = Uri.Builder().scheme("appdar").authority("widget-launch")
                .appendPath(widgetId.toString()).appendPath(target).build()
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

    private fun options(): android.os.Bundle? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Only these user-tapped widget activity intents opt in, not
            // background refreshes or scheduled broadcasts.
            ActivityOptions.makeBasic()
                .setPendingIntentCreatorBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                ).toBundle()
        } else null

    fun forApp(context: Context, widgetId: Int, packageName: String): PendingIntent =
        PendingIntent.getActivity(
            context, widgetId, base(context, widgetId, packageName).apply {
                putExtra(LaunchProxyActivity.EXTRA_PACKAGE_NAME, packageName)
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE, options()
        )

    fun forCollection(context: Context, widgetId: Int): PendingIntent =
        PendingIntent.getActivity(
            context, widgetId, base(context, widgetId, "collection"),
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
            options()
        )

    fun fillIn(packageName: String): Intent = Intent().apply {
        putExtra(LaunchProxyActivity.EXTRA_PACKAGE_NAME, packageName)
    }
}

/** A private foreground trampoline to launch the app selected by a widget tap. */
class LaunchProxyActivity : Activity() {
    companion object {
        private const val TAG = "LaunchProxyActivity"
        const val EXTRA_PACKAGE_NAME = "package_name"
    }

    private var handled = false

    override fun onPostResume() {
        super.onPostResume()
        if (handled) return
        handled = true
        record("App tap received")
        try {
            val target = intent.getStringExtra(EXTRA_PACKAGE_NAME)
            if (target.isNullOrBlank() || !target.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) {
                record("App tap missing or invalid target")
                return
            }
            val launch = packageManager.getLaunchIntentForPackage(target)
            if (launch != null && tryLaunch(launch)) {
                record("Installed app launch requested")
                return
            }
            // A launcher intent can resolve even when package visibility limits queries.
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryLaunch(launcher)) {
                record("Installed app launch requested (launcher fallback)")
                return
            }
            val market = Uri.Builder().scheme("market").authority("details")
                .appendQueryParameter("id", target).build()
            val web = Uri.Builder().scheme("https").authority("play.google.com")
                .appendPath("store").appendPath("apps").appendPath("details")
                .appendQueryParameter("id", target).build()
            if (tryLaunch(Intent(Intent.ACTION_VIEW, market)) ||
                tryLaunch(Intent(Intent.ACTION_VIEW, web))) {
                record("App store launch requested")
            } else {
                record("App launch failed: no available handler")
                Toast.makeText(this, "Unable to open this app", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Widget launch failed", e)
            record("App launch failed: ${e.javaClass.simpleName}")
            Toast.makeText(this, "Unable to open this app", Toast.LENGTH_SHORT).show()
        } finally {
            finish()
        }
    }

    private fun tryLaunch(target: Intent): Boolean = try {
        startActivity(target)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun record(message: String) {
        Log.d(TAG, message)
        try {
            EntryPointAccessors.fromApplication(applicationContext, WidgetListEntryPoint::class.java)
                .nearbyBranchFinder().recordWidgetDiagnostic(message)
        } catch (e: Exception) {
            Log.d(TAG, "Widget diagnostic unavailable", e)
        }
    }
}
