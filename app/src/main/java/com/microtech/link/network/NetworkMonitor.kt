package com.microtech.link.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import com.microtech.BuildConfig
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.DateTimeException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.suspendCancellableCoroutine

internal data class PhoneNetwork(val name: String, val metered: Boolean, val connector: NetworkConnector)

/** A connector is tied to the same Android Network for DNS, address selection and connect. */
internal fun interface NetworkConnector {
    suspend fun connect(host: String, track: (Socket) -> Unit): Socket
    fun permits(host: String): Boolean = validHost(host)
}

internal fun phoneNetworkChanges(context: Context): Flow<PhoneNetwork?> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION")
    val resolver = if (Build.VERSION.SDK_INT >= 37) DnsResolver(context, context.mainLooper)
        else DnsResolver.getInstance()
    val listener = object : ConnectivityManager.NetworkCallback() {
        private var selected: Network? = null
        private var route: PhoneNetwork? = null
        private var blocked = false

        override fun onAvailable(network: Network) {
            if (selected != network) {
                selected = network
                blocked = false
                route = null
                trySend(null)
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network != selected) return
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            val name = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
                else -> "其他网络"
            }
            val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            route = if (validated) PhoneNetwork(name, metered, AndroidConnector(network, resolver)) else null
            trySend(if (blocked) null else route)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (network != selected) return
            this.blocked = blocked
            trySend(if (blocked) null else route)
        }

        override fun onLost(network: Network) {
            if (network != selected) return
            selected = null
            route = null
            trySend(null)
        }
    }
    manager.registerDefaultNetworkCallback(listener)
    awaitClose { manager.unregisterNetworkCallback(listener) }
}.distinctUntilChanged()

internal fun networkUtcMillis(): Long? = try {
    SystemClock.currentNetworkTimeClock().millis()
} catch (_: DateTimeException) {
    null
}

internal fun validHost(host: String): Boolean {
    if (host.length !in 1..253 || '.' !in host || host.any { it.code > 127 }) return false
    val labels = host.lowercase().split('.')
    if (labels.last() in setOf("localhost", "local", "internal", "invalid", "test", "onion", "lan") ||
        host.equals("home.arpa", true) || host.endsWith(".home.arpa", true)
    ) return false
    if (labels.last().all { it in '0'..'9' } || labels.last().matches(Regex("0x[0-9a-f]+"))) return false
    return labels.all { label ->
        label.length in 1..63 && label.first() != '-' && label.last() != '-' &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }
}

/** Reject non-public and special-purpose destinations before the checked address is used. */
internal fun publicAddress(address: InetAddress): Boolean {
    val bytes = address.address.map { it.toInt() and 255 }
    fun publicV4(ip: List<Int>): Boolean {
        val (a, b, c) = ip
        return when (a) {
            0, 10, 127 -> false
            100 -> b !in 64..127
            169 -> b != 254
            172 -> b !in 16..31
            192 -> b != 168 && !(b == 0 && (c == 0 || c == 2)) && !(b == 88 && c == 99)
            198 -> b !in 18..19 && !(b == 51 && c == 100)
            203 -> !(b == 0 && c == 113)
            else -> a < 224
        }
    }
    if (bytes.size == 4) return publicV4(bytes)
    if (bytes.take(4) == listOf(0, 100, 255, 155) && bytes.subList(4, 12).all { it == 0 }) {
        return publicV4(bytes.takeLast(4))
    }
    if (bytes[0] !in 0x20..0x3f) return false
    if (bytes[0] == 0x20 && bytes[1] == 1) {
        if (bytes[2] < 2 || bytes[2] == 0xd && bytes[3] == 0xb8) return false
    }
    if (bytes[0] == 0x20 && bytes[1] == 2) return false
    return !(bytes[0] == 0x3f && bytes[1] == 0xff && bytes[2] < 16)
}

private data class AndroidConnector(val network: Network, val resolver: DnsResolver) : NetworkConnector {
    private suspend fun resolve(host: String) = suspendCancellableCoroutine { pending ->
        val signal = CancellationSignal()
        pending.invokeOnCancellation { signal.cancel() }
        resolver.query(
            network, "$host.", DnsResolver.FLAG_EMPTY, Runnable::run, signal,
            object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                    if (rcode == 0 && answer.isNotEmpty()) pending.resume(answer)
                    else pending.resumeWithException(NetworkFailure(NetworkError.DNS))
                }

                override fun onError(error: DnsResolver.DnsException) {
                    pending.resumeWithException(NetworkFailure(NetworkError.DNS))
                }
            },
        )
    }

    override suspend fun connect(host: String, track: (Socket) -> Unit): Socket {
        if (!validHost(host)) throw NetworkFailure(NetworkError.DENIED)
        val start = SystemClock.elapsedRealtime()
        val addresses = resolve(host).filter(::publicAddress)
        val resolved = SystemClock.elapsedRealtime()
        if (addresses.isEmpty()) throw NetworkFailure(NetworkError.DENIED)
        var reason = NetworkError.CONNECT
        for ((index, address) in addresses.withIndex()) {
            val remaining = 7500L - (SystemClock.elapsedRealtime() - start)
            if (remaining <= 0) throw NetworkFailure(NetworkError.TIMEOUT)
            val timeout = if (index == addresses.lastIndex) remaining else minOf(2200L, remaining)
            val socket = Socket(Proxy.NO_PROXY)
            try {
                track(socket)
                network.bindSocket(socket)
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, 443), timeout.toInt())
                if (BuildConfig.DEBUG) {
                    val elapsed = SystemClock.elapsedRealtime() - resolved
                    Log.d("MtNetwork", "dns_ms=${resolved - start} tcp_ms=$elapsed ipv=${if (address.address.size == 4) 4 else 6}")
                }
                return socket
            } catch (error: IOException) {
                socket.close()
                reason = if (error is SocketTimeoutException) NetworkError.TIMEOUT else NetworkError.CONNECT
            }
        }
        throw NetworkFailure(reason)
    }
}
