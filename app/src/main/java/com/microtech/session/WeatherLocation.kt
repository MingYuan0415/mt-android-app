package com.microtech.session

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

enum class WeatherSharing { ASK, OFF, ON, CLEAR_PENDING }
enum class WeatherUpdate { IDLE, SYNCING, SYNCED, NO_FIX, FAILED }

internal class WeatherCoordinates private constructor(val latitudeE2: Int, val longitudeE2: Int) {
    companion object {
        fun fromDegrees(latitude: Double, longitude: Double): WeatherCoordinates? {
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
            return WeatherCoordinates((latitude * 100).roundToInt(), (longitude * 100).roundToInt())
        }
    }
}

internal interface WeatherLocationAccess {
    val permissionGranted: Boolean
    fun sharing(address: String): WeatherSharing
    fun save(address: String, sharing: WeatherSharing)
    fun revokeAll()
    suspend fun current(): WeatherCoordinates?
}

internal class AndroidWeatherLocation(private val context: Context) : WeatherLocationAccess {
    private val preferences = context.getSharedPreferences("weather_sharing", Context.MODE_PRIVATE)
    override val permissionGranted: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    override fun sharing(address: String): WeatherSharing =
        preferences.getString(address, null)?.let(WeatherSharing::valueOf) ?: WeatherSharing.ASK

    override fun save(address: String, sharing: WeatherSharing) {
        preferences.edit { putString(address, sharing.name) }
    }

    override fun revokeAll() {
        val enabled = preferences.all.filterValues { it == WeatherSharing.ON.name }.keys
        if (enabled.isNotEmpty()) preferences.edit {
            for (address in enabled) putString(address, WeatherSharing.CLEAR_PENDING.name)
        }
    }

    override suspend fun current(): WeatherCoordinates? = try {
        requestFix()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        // Android can remove a provider or revoke permission during a request.
        null
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFix(): WeatherCoordinates? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        if (!permissionGranted || !manager.isLocationEnabled) return null
        val provider = listOf(
            LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER,
        ).firstOrNull { manager.isProviderEnabled(it) } ?: return null
        val fix = withTimeoutOrNull(15_000L) {
            suspendCancellableCoroutine<Location?> { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                manager.getCurrentLocation(provider, signal, context.mainExecutor) { continuation.resume(it) }
            }
        } ?: return null
        if (fix.elapsedRealtimeAgeMillis > 120_000L) return null
        return WeatherCoordinates.fromDegrees(fix.latitude, fix.longitude)
    }
}
