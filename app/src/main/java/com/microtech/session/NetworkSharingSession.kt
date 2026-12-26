package com.microtech.session

import android.content.Context
import androidx.core.content.edit
import com.microtech.BuildConfig
import com.microtech.link.network.NetworkControl
import com.microtech.link.network.NetworkError
import com.microtech.link.network.NetworkProtocol
import com.microtech.link.network.NetworkRelay
import com.microtech.link.network.NetworkRoute
import com.microtech.link.network.NetworkSnapshot
import com.microtech.link.network.PhoneNetwork
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.stream.StreamRefused
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class NetworkSharingState(
    val binding: UUID? = null,
    val enabled: Boolean = false,
    val allowMetered: Boolean = true,
    val phone: String? = null,
    val metered: Boolean = false,
    val available: Boolean = false,
    val route: NetworkRoute = NetworkRoute.OFFLINE,
    val active: Boolean = false,
    val busy: Boolean = false,
    val uploadRate: Long = 0,
    val downloadRate: Long = 0,
    val uploaded: Long = 0,
    val downloaded: Long = 0,
    val error: String? = null,
)

interface NetworkSharingActions {
    val state: StateFlow<NetworkSharingState>
    fun setEnabled(binding: UUID, enabled: Boolean)
    fun setAllowMetered(binding: UUID, allowed: Boolean)
    fun probe(binding: UUID)
}

internal data class SharingOptions(val enabled: Boolean = false, val allowMetered: Boolean = true)

internal interface SharingStore {
    fun load(binding: UUID): NetworkSharingState
    fun save(binding: UUID, options: SharingOptions)
    fun add(binding: UUID, up: Long, down: Long)
}

internal class AndroidSharingStore(context: Context) : SharingStore {
    private val prefs = context.getSharedPreferences("network_sharing", Context.MODE_PRIVATE)

    override fun load(binding: UUID) = NetworkSharingState(
        binding, prefs.getBoolean("$binding.enabled", false), prefs.getBoolean("$binding.metered", true),
        uploaded = prefs.getLong("$binding.up", 0),
        downloaded = prefs.getLong("$binding.down", 0),
    )

    override fun save(binding: UUID, options: SharingOptions) {
        prefs.edit {
            putBoolean("$binding.enabled", options.enabled)
            putBoolean("$binding.metered", options.allowMetered)
        }
    }

    override fun add(binding: UUID, up: Long, down: Long) {
        prefs.edit {
            putLong("$binding.up", prefs.getLong("$binding.up", 0) + up)
            putLong("$binding.down", prefs.getLong("$binding.down", 0) + down)
        }
    }
}

/** Service main-thread owner. A different endpoint always retires the old socket set. */
internal class NetworkSharingSession(
    private val scope: CoroutineScope,
    private val store: SharingStore,
    private val networks: Flow<PhoneNetwork?>,
    private val utcMillis: () -> Long?,
    private val filesBusy: () -> Boolean,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : NetworkSharingActions {
    private val mutable = MutableStateFlow(NetworkSharingState())
    override val state = mutable.asStateFlow()
    private var current: Sharing? = null

    // GATT retires the stream before reporting link loss. The attached control
    // still holds the last authenticated snapshot until the service detaches it.
    fun playbackBinding(): UUID? {
        val snapshot = current?.control?.snapshots?.value ?: return null
        return snapshot.binding.takeIf { snapshot.playback && state.value.enabled && state.value.available }
    }

    fun sharingEnabled(binding: UUID): Boolean = store.load(binding).enabled

    fun attach(endpoint: StreamEndpoint?) {
        if (endpoint === current?.endpoint) return
        val previous = current
        current = null
        previous?.stop()
        val control = endpoint?.network
        if (control == null || !endpoint.info.supports(StreamPurpose.NETWORK)) {
            mutable.value = NetworkSharingState()
            return
        }
        val initial = store.load(control.snapshots.value.binding)
        mutable.value = initial
        val sharing = Sharing(endpoint, control, initial)
        current = sharing
        sharing.start()
    }

    override fun setEnabled(binding: UUID, enabled: Boolean) {
        current?.takeIf { it.binding == binding }?.change { copy(enabled = enabled) }
    }

    override fun setAllowMetered(binding: UUID, allowed: Boolean) {
        current?.takeIf { it.binding == binding }?.change { copy(allowMetered = allowed) }
    }

    override fun probe(binding: UUID) {
        val owner = current ?: return
        if (binding != owner.binding || !state.value.available ||
            !owner.endpoint.info.supports(StreamPurpose.DIAGNOSTICS)
        ) return
        scope.launch {
            if (owner === current) owner.write(NetworkProtocol.diagnostic(owner.control.snapshots.value, 2, 0))
        }
    }

    suspend fun beforeFile(endpoint: StreamEndpoint) {
        val owner = current ?: return
        if (endpoint !== owner.endpoint || endpoint.info.simultaneousFilesAndNetwork) return
        if (owner.control.snapshots.value.playback && owner.tunnel?.isActive == true) {
            throw NetworkPlaybackBusy()
        }
        if (owner.tunnel?.isActive == true && owner.control.snapshots.value.active) {
            withTimeoutOrNull(2000) { owner.control.snapshots.first { !it.active || it.playback } }
            if (owner.control.snapshots.value.playback) throw NetworkPlaybackBusy()
        }
        owner.tunnel?.cancelAndJoin()
    }

    private inner class Sharing(
        val endpoint: StreamEndpoint,
        val control: NetworkControl,
        initial: NetworkSharingState,
    ) {
        val binding = control.snapshots.value.binding
        private var options = SharingOptions(initial.enabled, initial.allowMetered)
        // Revoking access cancels the relay immediately. Even when a quick re-enable
        // restores identical options, the collector must re-evaluate admission.
        private val policies = Channel<SharingOptions>(Channel.CONFLATED)
        private var route: PhoneNetwork? = null
        private var lastRequest = 0
        private var published = false
        private var lastAdvertised: PhoneNetwork? = null
        private var clockSent = false
        private val up = AtomicLong()
        private val down = AtomicLong()
        private var savedUp = 0L
        private var savedDown = 0L
        private var requestError: String? = null
        private var previousTime = nowMs()
        var tunnel: Job? = null
        private var session: Job? = null

        private fun show(transform: NetworkSharingState.() -> NetworkSharingState) {
            if (current === this) mutable.update { it.transform() }
        }

        fun start() {
            policies.trySend(options)
            session = scope.launch {
                try {
                    coroutineScope {
                        launch {
                            control.snapshots.collect { device ->
                                show {
                                    copy(route = device.route, active = device.active,
                                        error = if (device.active && !active) null else error)
                                }
                                if (device.request == 0) lastRequest = 0
                                if (device.route != NetworkRoute.PHONE) clockSent = false
                                serve(device)
                                syncClock(device)
                            }
                        }
                        launch {
                            var seconds = 0
                            while (isActive) {
                                delay(1000)
                                sample()
                                // Android can validate a newly connected network before its clock has a sample.
                                if (++seconds == 60) {
                                    seconds = 0
                                    syncClock(control.snapshots.value)
                                }
                                if (mutable.value.busy && !filesBusy()) {
                                    show { copy(busy = false) }
                                }
                            }
                        }
                        var retry: Job? = null
                        combine(networks.onStart { emit(null) }, policies.receiveAsFlow()) { net, policy -> net to policy }
                            .collect { (net, policy) ->
                                retry?.cancelAndJoin()
                                applyPolicy(net, policy)
                                // A failed GATT write can leave a restored switch on with no further network event.
                                if (!published) retry = launch {
                                    delay(1000)
                                    if (options === policy) applyPolicy(net, policy)
                                }
                            }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    route = null
                    tunnel?.cancelAndJoin()
                    sample()
                    if (current === this@Sharing && lastAdvertised != null) {
                        write(NetworkProtocol.state(control.snapshots.value, false, false))
                    }
                    show {
                        copy(phone = null, available = false, active = false, busy = false,
                            uploadRate = 0, downloadRate = 0, error = "网络状态获取失败，请重新连接设备")
                    }
                }
            }
        }

        fun change(action: SharingOptions.() -> SharingOptions) {
            val next = options.action()
            store.save(binding, next)
            if (!next.enabled || (route?.metered == true && !next.allowMetered)) {
                route = null
                tunnel?.cancel()
                show { copy(available = false, active = false) }
            }
            show { copy(enabled = next.enabled, allowMetered = next.allowMetered, error = null) }
            options = next
            policies.trySend(next)
        }

        fun stop() {
            route = null
            session?.cancel()
            tunnel?.cancel()
            sample()
        }

        private fun sample() {
            val now = nowMs()
            val elapsed = (now - previousTime).coerceAtLeast(1)
            val upBytes = up.get() - savedUp
            val downBytes = down.get() - savedDown
            previousTime = now
            savedUp += upBytes
            savedDown += downBytes
            if (upBytes + downBytes > 0) store.add(binding, upBytes, downBytes)
            // Other sockets on the same CoC can keep receiving after one request fails.
            show {
                copy(uploaded = uploaded + upBytes, downloaded = downloaded + downBytes,
                    uploadRate = upBytes * 1000 / elapsed, downloadRate = downBytes * 1000 / elapsed,
                    error = if (downBytes > 0 && error == requestError) null else error)
            }
            if (downBytes > 0) requestError = null
        }

        private suspend fun applyPolicy(net: PhoneNetwork?, policy: SharingOptions) {
            val allowed = net?.takeIf { policy.enabled && (policy.allowMetered || !it.metered) }
            show { copy(phone = net?.name, metered = net?.metered == true) }
            if (published && allowed == lastAdvertised && route == allowed) return
            val changed = lastAdvertised?.connector != allowed?.connector
            if (changed || allowed == null) {
                route = null
                tunnel?.cancelAndJoin()
                lastRequest = 0
                clockSent = false
                show { copy(available = false, active = false, busy = false, error = null) }
            }
            val device = control.snapshots.value
            if (changed && lastAdvertised != null && allowed != null) {
                published = write(NetworkProtocol.state(device, false, false))
                if (!published) return
                lastAdvertised = null
            }
            if (current !== this || options !== policy) return
            published = write(NetworkProtocol.state(device, allowed != null, allowed?.metered == true))
            if (!published) return
            lastAdvertised = allowed
            if (current !== this || options !== policy) return
            route = allowed
            show { copy(available = allowed != null, error = null) }
            if (allowed != null) {
                serve(control.snapshots.value)
                syncClock(control.snapshots.value)
            }
        }

        private suspend fun syncClock(device: NetworkSnapshot) {
            if (clockSent || current !== this || route == null || device.route != NetworkRoute.PHONE) return
            val epoch = utcMillis() ?: return
            clockSent = true
            if (!write(NetworkProtocol.time(device, epoch))) clockSent = false
        }

        suspend fun write(value: ByteArray): Boolean = try {
            control.write(value)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            show { copy(error = "网络共享设置同步失败，请重试") }
            false
        }

        private suspend fun serve(device: NetworkSnapshot) {
            val net = route ?: return
            if (current !== this || device.request == 0 || device.request == lastRequest ||
                tunnel?.isActive == true
            ) return
            lastRequest = device.request
            if (filesBusy() && !endpoint.info.simultaneousFilesAndNetwork) {
                show { copy(busy = true) }
                write(NetworkProtocol.reject(device, NetworkError.BUSY))
                return
            }
            show { copy(busy = false, error = null) }
            val started = nowMs()
            val worker = scope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext[Job]
                try {
                    endpoint.withStream(StreamPurpose.NETWORK) { stream ->
                        if (stream.bindingId != binding) throw IOException("设备绑定已变化")
                        if (BuildConfig.DEBUG) android.util.Log.d("MtNetwork", "coc_ms=${nowMs() - started}")
                        NetworkRelay(stream, net.connector, { sent, received ->
                            up.addAndGet(sent.toLong())
                            down.addAndGet(received.toLong())
                        }, { reason ->
                            scope.launch {
                                if (route == net && tunnel === owner) {
                                    requestError = networkFailureText(reason)
                                    show { copy(error = requestError) }
                                }
                            }
                        }).run()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (current === this@Sharing && route == net) {
                        val busy = error is StreamRefused && error.status == 2
                        val reason = if (busy) NetworkError.BUSY else NetworkError.IO
                        val latest = control.snapshots.value
                        if (latest.request == device.request) write(NetworkProtocol.reject(device, reason))
                        if (busy || latest.active || latest.request != 0) {
                            requestError = null
                            show { copy(busy = busy, error = if (busy) "设备数据通道忙，请稍后重试" else "数据通道已中断") }
                        }
                    }
                } finally {
                    if (tunnel === coroutineContext[Job]) {
                        tunnel = null
                        scope.launch { serve(control.snapshots.value) }
                    }
                }
            }
            tunnel = worker
            worker.start()
        }
    }
}

internal class NetworkPlaybackBusy : IOException("设备正在通过手机网络播放，请先停止播放")

private fun networkFailureText(reason: NetworkError): String = when (reason) {
    NetworkError.BUSY -> "网络请求繁忙，请稍后重试"
    NetworkError.DENIED -> "仅支持公网域名的 443 端口"
    NetworkError.DNS -> "域名解析失败"
    NetworkError.TIMEOUT -> "网络连接超时"
    NetworkError.OFFLINE -> "手机网络不可用"
    NetworkError.CONNECT -> "无法连接远端服务器"
    NetworkError.INVALID -> "网络共享协议错误"
    NetworkError.IO -> "网络请求中断"
    NetworkError.RESOURCES -> "可用连接不足"
}
