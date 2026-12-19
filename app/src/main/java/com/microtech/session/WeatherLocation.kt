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
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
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

    @SuppressLint("MissingPermission")
    override suspend fun current(): WeatherCoordinates? = locationOrNull {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        if (!permissionGranted || !manager.isLocationEnabled) return null
        val providers = listOf(
            LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER,
        ).filter(manager::isProviderEnabled)
        findWeatherLocation(
            providers,
            cached = { manager.getLastKnownLocation(it)?.toWeatherFix() },
            request = { provider ->
                suspendCancellableCoroutine<Location?> { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    manager.getCurrentLocation(provider, signal, context.mainExecutor) { continuation.resume(it) }
                }?.toWeatherFix()
            },
        )
    }

    private fun Location.toWeatherFix() = WeatherFix(latitude, longitude, elapsedRealtimeAgeMillis)
}

internal class WeatherFix(val latitude: Double, val longitude: Double, val ageMillis: Long) {
    fun coordinates(): WeatherCoordinates? =
        if (ageMillis in 0L..120_000L) WeatherCoordinates.fromDegrees(latitude, longitude) else null
}

internal suspend fun findWeatherLocation(
    providers: List<String>,
    cached: (String) -> WeatherFix?,
    request: suspend (String) -> WeatherFix?,
): WeatherCoordinates? {
    val recent = providers.mapNotNull { locationOrNull { cached(it) } }
        .sortedBy { it.ageMillis }
        .firstNotNullOfOrNull { it.coordinates() }
    if (recent != null) return recent

    val active = providers.filterNot { it == LocationManager.GPS_PROVIDER }.ifEmpty { providers }
    return withTimeoutOrNull(15_000L) {
        channelFlow {
            for (provider in active) launch {
                val fix = locationOrNull { request(provider) }
                fix?.coordinates()?.let { send(it) }
            }
        }.firstOrNull()
    }
}

private inline fun <T> locationOrNull(block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: RuntimeException) {
    null
}
