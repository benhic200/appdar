package com.benhic.appdar.feature.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Platform location works without Google Play; sandboxed Play is an optional additional source. */
class RealLocationProvider(private val context: Context) : LocationProvider {
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val executor = java.util.concurrent.Executor { it.run() }
    private val mutex = Mutex()
    private var lastFix: Location? = null
    private var lastAttemptMs = -10_000L
    private var previousFinePermission = false

    override suspend fun getCurrentLocation(): Location? = mutex.withLock {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        if (fine != previousFinePermission) {
            lastFix = null
            previousFinePermission = fine
            lastAttemptMs = -10_000L
        }
        if (!fine && !granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            lastFix = null
            return@withLock null
        }
        if (!LocationManagerCompat.isLocationEnabled(manager)) {
            lastFix = null
            return@withLock null
        }

        val providers = manager.getProviders(true).filter { fine || it != LocationManager.GPS_PROVIDER }
        val cached = (providers.mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        } + listOfNotNull(lastFix)).filter { age(it) in 0..MAX_FALLBACK_AGE_MS }
            .maxByOrNull { it.elapsedRealtimeNanos }

        if (cached != null && age(cached) <= FRESH_AGE_MS) return@withLock cached

        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastAttemptMs < 5_000L) return@withLock cached
        lastAttemptMs = now

        // Race native providers and optional Play Services under one deadline. Passive is cache-only.
        val fresh = withTimeoutOrNull(4_000L) {
            coroutineScope {
                val results = Channel<Location?>(Channel.UNLIMITED)
                val jobs = providers.filter { it != LocationManager.PASSIVE_PROVIDER }.map { provider ->
                    launch { results.send(nativeFix(provider)) }
                }.toMutableList()
                if (runCatching {
                    GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
                }.getOrDefault(false)) {
                    jobs += launch { results.send(playFix()) }
                }
                try {
                    var fix: Location? = null
                    repeat(jobs.size) {
                        val candidate = results.receive()
                        if (candidate != null && age(candidate) in 0..MAX_FALLBACK_AGE_MS) {
                            fix = candidate
                            return@coroutineScope fix
                        }
                    }
                    fix
                } finally {
                    jobs.forEach { it.cancel() }
                    results.close()
                }
            }
        }
        val result = listOfNotNull(fresh, cached).maxByOrNull { it.elapsedRealtimeNanos }
        lastFix = result
        result
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun age(location: Location): Long =
        (android.os.SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L

    private suspend fun nativeFix(provider: String): Location? = suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationSignal()
        continuation.invokeOnCancellation { cancellation.cancel() }
        try {
            LocationManagerCompat.getCurrentLocation(manager, provider, cancellation, executor) {
                if (continuation.isActive) continuation.resume(it)
            }
        } catch (_: Exception) {
            if (continuation.isActive) continuation.resume(null)
        }
    }

    private suspend fun playFix(): Location? = suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationTokenSource()
        continuation.invokeOnCancellation { cancellation.cancel() }
        try {
            LocationServices.getFusedLocationProviderClient(context)
                .getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cancellation.token)
                .addOnCompleteListener(executor) { task ->
                    if (continuation.isActive) continuation.resume(if (task.isSuccessful) task.result else null)
                }
        } catch (_: Exception) {
            if (continuation.isActive) continuation.resume(null)
        }
    }

    companion object {
        private const val FRESH_AGE_MS = 60_000L
        private const val MAX_FALLBACK_AGE_MS = 15 * 60_000L
    }
}
