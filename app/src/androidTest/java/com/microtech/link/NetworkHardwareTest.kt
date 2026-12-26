package com.microtech.link

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.DeviceLinkApplication
import com.microtech.link.ble.V1BleTransport
import com.microtech.link.file.DeviceFileClient
import com.microtech.link.network.NetworkControl
import com.microtech.link.network.NetworkConnector
import com.microtech.link.network.NetworkProtocol
import com.microtech.link.network.NetworkRoute
import com.microtech.link.network.PhoneNetwork
import com.microtech.link.network.networkUtcMillis
import com.microtech.link.network.phoneNetworkChanges
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1SyncResult
import com.microtech.link.v1.WifiState
import com.microtech.session.NetworkPlaybackBusy
import com.microtech.session.NetworkSharingSession
import com.microtech.session.NetworkSharingState
import com.microtech.session.SharingOptions
import com.microtech.session.SharingStore
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Requires an explicit opt-in and the app's already bonded peer. All sharing options are in memory. */
class NetworkHardwareTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app get() = instrumentation.targetContext.applicationContext as DeviceLinkApplication
    @Volatile private var fileBusy = false

    private object ProbeStore : SharingStore {
        override fun load(binding: UUID) = NetworkSharingState(binding)
        override fun save(binding: UUID, options: SharingOptions) = Unit
        override fun add(binding: UUID, up: Long, down: Long) = Unit
    }

    @Test
    fun pairedPeer() {
        assumeTrue(args.getString("hardware") == "network")
        val address = requireNotNull(app.preferredDeviceStore.device).address
        val mode = args.getString("probe") ?: "status"
        val client = V1DeviceLinkClient(V1BleTransport(app))
        runBlocking {
            val events = launch { client.events.collect {} }
            try {
                client.connect(address, requireBond = true)
                val sync = client.syncAfterConnect() as V1SyncResult.Ready
                val info = client.streamEndpoint?.info
                record("sync mtu=${client.attMtu} capabilities=${info?.capabilities} wifi=${sync.snapshot.wifi.state}")
                val endpoint = requireNotNull(client.streamEndpoint)
                val control = requireNotNull(endpoint.network)
                val diagnostic = endpoint.info.supports(StreamPurpose.DIAGNOSTICS)
                if (mode == "restore") {
                    wifi(client, true)
                    return@runBlocking
                }
                val network = withTimeout(10_000) { phoneNetworkChanges(app).filterNotNull().first() }
                check(network.name == "Wi-Fi" && !network.metered)
                record("network=${network.name} networkClock=${networkUtcMillis() != null} route=${control.snapshots.value.route}")
                if (mode == "security") {
                    val original = control.snapshots.value
                    val stale = original.copy(generation = original.generation + 1)
                    val other = original.copy(binding = UUID.randomUUID())
                    check(runCatching { control.probe(2) }.isFailure)
                    check(runCatching { control.write(NetworkProtocol.state(stale, true, false)) }.isFailure)
                    check(runCatching { control.write(NetworkProtocol.state(other, true, false)) }.isFailure)
                    check(runCatching { control.probe(2) }.isFailure)
                    record("denied before sharing, stale generation and wrong persistent binding")
                }
                val variant = args.getString("cert") ?: "valid"
                val fixture = if (diagnostic) NetworkFixture(this, instrumentation.context, variant, network.connector) else null
                val routes = MutableStateFlow<PhoneNetwork?>(network.copy(connector = fixture ?: network.connector))
                val sharing = NetworkSharingSession(this, ProbeStore, routes, ::networkUtcMillis, { fileBusy })
                val binding = control.snapshots.value.binding
                val observer = launch {
                    var error: String? = null
                    sharing.state.collect { state ->
                        if (state.error != null && state.error != error) record("relayError=${state.error}")
                        error = state.error
                    }
                }
                val restore = args.getString("offline") == "true" && sync.snapshot.wifi.state == WifiState.CONNECTED
                try {
                    sharing.attach(endpoint)
                    sharing.setEnabled(binding, true)
                    withTimeout(10_000) { sharing.state.first { it.available } }
                    if (restore) wifi(client, false)
                    if (args.getString("offline") == "true") {
                        withTimeout(15_000) { control.snapshots.first { it.route == NetworkRoute.PHONE } }
                    }
                    delay(800)
                    record("enabled route=${control.snapshots.value.route} diagnostic=$diagnostic")
                    if (diagnostic) control.probe(21)
                    delay(350)
                    checkConnection(mode, client, sharing, routes, fixture)
                } finally {
                    sharing.setEnabled(binding, false)
                    delay(650)
                    sharing.attach(null)
                    observer.cancelAndJoin()
                    fixture?.close()
                    if (restore && client.getStatus().state != WifiState.CONNECTED) restoreWifi(client)
                }
            } finally {
                client.close()
                events.cancelAndJoin()
            }
        }
    }

    private suspend fun checkConnection(
        mode: String,
        client: V1DeviceLinkClient,
        sharing: NetworkSharingSession,
        routes: MutableStateFlow<PhoneNetwork?>,
        fixture: NetworkFixture?,
    ) {
        val endpoint = requireNotNull(client.streamEndpoint)
        val control = requireNotNull(endpoint.network)
        val binding = control.snapshots.value.binding
        val diagnostic = endpoint.info.supports(StreamPurpose.DIAGNOSTICS)
        if (mode == "status" || mode == "production") {
            if (mode == "production") check(!diagnostic)
            if (mode == "production" && args.getString("offline") == "true") {
                // A configured device refreshes its weather location on a new route.
                // Exercise the production DNS and TCP path without a test endpoint.
                val traffic = withTimeout(60_000) {
                    sharing.state.first {
                        it.route == NetworkRoute.PHONE && it.uploaded > 0 && it.downloaded > 0 && !it.active
                    }
                }
                record("production phone up=${traffic.uploaded} down=${traffic.downloaded} gatt=${client.getStatus().state}")
            }
            sharing.beforeFile(endpoint)
            val page = DeviceFileClient(endpoint).list(bindingId = binding)
            record("files=${page.entries.size} status=${client.getStatus().state}")
            if (!diagnostic) {
                check(runCatching { control.probe(2) }.isFailure)
                record("diagnostic rejected")
            }
            return
        }
        check(diagnostic)
        if (mode == "recovery") {
            // The isolated recovery build hides saved APs only in its initial automatic sweep.
            val start = SystemClock.elapsedRealtime()
            check(control.snapshots.value.route == NetworkRoute.PHONE)
            var queries = 0
            withTimeout(970_000) {
                while (control.snapshots.value.route == NetworkRoute.PHONE) {
                    client.getStatus()
                    control.probe(21)
                    queries++
                    if (queries % 4 == 0) record("recovery waiting gatt=$queries")
                    delay(15_000)
                }
            }
            check(control.snapshots.value.route == NetworkRoute.WIFI)
            check(client.getStatus().state == WifiState.CONNECTED)
            control.probe(21)
            record("recovery WIFI elapsed=${SystemClock.elapsedRealtime() - start} gatt=$queries")
            return
        }
        if (mode == "security") {
            control.probe(5)
            withTimeout(15000) { control.snapshots.first { it.active } }
            withTimeout(15000) { control.snapshots.first { !it.active } }
            check(requireNotNull(fixture).completed.get() == 1)
            record("current binding allowed after rejected writes")
            return
        }
        if (mode == "fallback") {
            check(control.snapshots.value.route == NetworkRoute.WIFI)
            control.probe(24)
            withTimeout(5000) { control.snapshots.first { it.route == NetworkRoute.PHONE } }
            delay(500)
            control.probe(21)
            delay(63000)
            control.probe(20)
            withTimeout(45000) { control.snapshots.first { it.route == NetworkRoute.WIFI } }
            control.probe(21)
            record("two direct failures selected phone and a successful Wi-Fi request restored priority")
            return
        }
        if (mode == "cycles") {
            channelCycles(client, sharing, control)
            check(requireNotNull(fixture).completed.get() == (args.getString("param")?.toInt() ?: 100))
            return
        }
        if (mode == "disconnect") {
            val previous = control.snapshots.value
            control.probe(4, 320)
            withTimeout(15_000) { sharing.state.first { it.active && it.downloaded > 0 } }
            val started = SystemClock.elapsedRealtime()
            client.disconnect()
            sharing.attach(null)
            check(!sharing.state.value.active && !sharing.state.value.available)
            check(runCatching { control.probe(5) }.isFailure)
            val retiredMs = SystemClock.elapsedRealtime() - started
            delay(1200)
            client.connect(requireNotNull(app.preferredDeviceStore.device).address, requireBond = true)
            check(client.syncAfterConnect() is V1SyncResult.Ready)
            val next = requireNotNull(client.streamEndpoint)
            val replacement = requireNotNull(next.network)
            check(replacement.snapshots.value.generation != previous.generation)
            check(replacement.snapshots.value.binding == binding)
            check(runCatching { replacement.write(NetworkProtocol.state(previous, true, false)) }.isFailure)
            sharing.attach(next)
            sharing.setEnabled(binding, true)
            withTimeout(10_000) { sharing.state.first { it.available } }
            replacement.probe(5)
            withTimeout(15_000) { replacement.snapshots.first { it.active } }
            withTimeout(15_000) { replacement.snapshots.first { !it.active } }
            check(requireNotNull(fixture).completed.get() == 1)
            record("PASS ACL loss retired_ms=$retiredMs fresh generation, HTTPS and GATT=${client.getStatus().state}")
            return
        }
        if (mode == "idle") {
            control.probe(5)
            withTimeout(12000) { control.snapshots.first { it.active } }
            withTimeout(12000) { control.snapshots.first { !it.active } }
            delay(12500)
            val directory = DeviceFileClient(endpoint).list(bindingId = binding)
            record("idle release and file reopen entries=${directory.entries.size}")
            control.probe(21)
            return
        }
        if (mode == "contention") {
            check(!endpoint.info.simultaneousFilesAndNetwork)
            val server = requireNotNull(fixture)
            fileBusy = true
            try {
                sharing.beforeFile(endpoint)
                endpoint.withStream(StreamPurpose.FILES) {
                    check(it.bindingId == binding)
                    control.probe(5)
                    withTimeout(5000) { sharing.state.first { it.busy } }
                    withTimeout(5000) { control.snapshots.first { it.request == 0 } }
                    check(server.requests.get() == 0)
                    record("PASS file owner kept CoC, network busy, GATT=${client.getStatus().state}")
                }
            } finally {
                fileBusy = false
            }
            withTimeout(5000) { sharing.state.first { !it.busy } }
            control.probe(5)
            withTimeout(15000) { control.snapshots.first { it.active } }
            withTimeout(15000) { control.snapshots.first { !it.active } }
            check(server.completed.get() == 1)
            record("PASS network resumed after file close")
            return
        }
        if (mode == "policy") {
            val wifi = requireNotNull(routes.value)
            routes.value = wifi.copy(name = "移动网络", metered = true)
            withTimeout(5000) { sharing.state.first { it.metered && it.available } }
            control.probe(4, 128)
            withTimeout(15000) { sharing.state.first { it.active && it.downloaded > 0 } }
            sharing.setAllowMetered(binding, false)
            withTimeout(5000) { sharing.state.first { !it.available } }
            withTimeout(5000) { control.snapshots.first { !it.active } }
            delay(500)
            check(runCatching { control.probe(2) }.isFailure)
            routes.value = wifi
            withTimeout(5000) { sharing.state.first { it.available } }
            val previous = sharing.state.value.downloaded
            control.probe(4, 128)
            withTimeout(15000) { sharing.state.first { it.active && it.downloaded > previous } }
            routes.value = wifi.copy(connector = object : NetworkConnector by wifi.connector {})
            withTimeout(5000) { control.snapshots.first { !it.active } }
            withTimeout(5000) { sharing.state.first { it.available } }
            control.probe(5)
            withTimeout(15000) { control.snapshots.first { it.active } }
            withTimeout(15000) { control.snapshots.first { !it.active } }
            routes.value = null
            withTimeout(5000) { sharing.state.first { it.phone == null && !it.available } }
            routes.value = wifi
            withTimeout(5000) { sharing.state.first { it.available } }
            val completed = requireNotNull(fixture).completed.get()
            check(completed > 0)
            sharing.setEnabled(binding, false)
            check(!sharing.state.value.available)
            sharing.setEnabled(binding, true)
            withTimeout(5000) { sharing.state.first { it.available } }
            control.probe(5)
            withTimeout(15000) { control.snapshots.first { it.active } }
            withTimeout(15000) { control.snapshots.first { !it.active } }
            check(fixture.completed.get() == completed + 1)
            control.probe(21)
            record("metered policy, default network, offline recovery and immediate re-enable passed")
            return
        }
        runProbe(mode.toInt(), client, control, sharing, fixture)
    }

    private suspend fun runProbe(
        id: Int,
        client: V1DeviceLinkClient,
        control: NetworkControl,
        sharing: NetworkSharingSession,
        fixture: NetworkFixture?,
    ) = coroutineScope {
        val endpoint = requireNotNull(client.streamEndpoint)
        val param = args.getString("param")?.toInt() ?: 1
        val limit = args.getString("seconds")?.toInt() ?: when (id) {
            1 -> 20 + param * 2
            3 -> 300
            4 -> 1860
            23 -> 50
            else -> 30
        }
        val started = SystemClock.elapsedRealtime()
        var queries = 0
        var observed = false
        var nextReport = 0L
        var extra = false
        var handover = args.getString("handover") == "true"
        if (handover) check(id == 4 && control.snapshots.value.route == NetworkRoute.PHONE)
        var fileWork: Job? = null
        val concurrentFiles = args.getString("files") == "true"
        if (concurrentFiles) check(endpoint.info.simultaneousFilesAndNetwork)
        if (concurrentFiles && (id == 23 || args.getString("fileFirst") == "true")) {
            val uploading = CompletableDeferred<Unit>()
            fileWork = launch {
                val probe = ConcurrentFileProbe(app, endpoint, ::record)
                if (id == 23) {
                    probe.run(0, 2) { uploading.complete(Unit) }
                } else {
                    probe.run(1_755_000L) { uploading.complete(Unit) }
                }
            }
            withTimeout(15000) { uploading.await() }
            record("file active before network request")
        }
        control.probe(id, param)
        val watch = launch {
            control.snapshots.collect { state -> if (state.active) observed = true }
        }
        try {
            while (true) {
                delay(if (id == 4 && observed) 3000 else 500)
                val elapsed = SystemClock.elapsedRealtime() - started
                val snapshot = control.snapshots.value
                val stats = sharing.state.value
                if (elapsed >= nextReport) {
                    client.getStatus()
                    queries++
                    record("id=$id ms=$elapsed active=${snapshot.active} playback=${snapshot.playback} " +
                        "up=${stats.uploaded} down=${stats.downloaded} gatt=$queries requests=${fixture?.requests} " +
                        "public=${fixture?.publicConnections}")
                    nextReport = elapsed + if (id == 4) 15000 else 3000
                }
                if (id == 4 && snapshot.playback && elapsed >= 12000 && !extra) {
                    if (!endpoint.info.simultaneousFilesAndNetwork) {
                        check(runCatching { sharing.beforeFile(endpoint) }.exceptionOrNull() is NetworkPlaybackBusy)
                        record("file contention rejected during playback")
                    }
                    control.probe(5)
                    if (concurrentFiles && fileWork == null) {
                        fileWork = launch { ConcurrentFileProbe(app, endpoint, ::record).run(1_755_000L) }
                    }
                    extra = true
                }
                if (handover && elapsed >= 25000 && snapshot.playback) {
                    val received = stats.downloaded
                    wifi(client, true)
                    withTimeout(15000) {
                        control.snapshots.first { it.route == NetworkRoute.WIFI && it.playback }
                        sharing.state.first { it.downloaded > received && it.active }
                    }
                    control.probe(21)
                    record("PASS Wi-Fi restored while phone playback continued")
                    handover = false
                }
                if (id == 4 && !handover && args.getString("cancel") == "true" && elapsed >= 18000 && snapshot.active) {
                    control.probe(6)
                    delay(500)
                }
                if (id == 1 && fixture?.publicConnections?.get() == param && !snapshot.active) break
                if (id !in listOf(1, 2, 20, 21, 22, 23) && observed && !snapshot.active && snapshot.request == 0) break
                if (elapsed >= limit * 1000L) break
            }
        } finally {
            watch.cancelAndJoin()
        }
        while (fileWork?.isActive == true) {
            client.getStatus()
            queries++
            delay(3000)
        }
        fileWork?.join()
        check(!handover) { "Playback stopped before Wi-Fi was restored" }
        delay(1300)
        val stats = sharing.state.value
        control.probe(21)
        record("end id=$id elapsed=${SystemClock.elapsedRealtime() - started} gatt=$queries " +
            "up=${stats.uploaded} down=${stats.downloaded} complete=${fixture?.completed} active=${stats.active} " +
            "public=${fixture?.publicConnections}")
        if (id == 1) check(requireNotNull(fixture).publicConnections.get() == param)
        if (id == 2) check(stats.downloaded > 0)
        if (id == 23) {
            check(requireNotNull(fixture).completed.get() == 4)
            check(!control.snapshots.value.playback)
        }
        if (id in listOf(3, 4, 5, 7) && args.getString("cancel") != "true") {
            val minimum = when (id) {
                4 -> 2
                7 -> param
                else -> 1
            }
            check(requireNotNull(fixture).completed.get() >= minimum)
            check(!stats.active)
        }
    }

    private suspend fun channelCycles(
        client: V1DeviceLinkClient,
        sharing: NetworkSharingSession,
        control: NetworkControl,
    ) {
        val endpoint = requireNotNull(client.streamEndpoint)
        val binding = control.snapshots.value.binding
        val files = DeviceFileClient(endpoint)
        val count = args.getString("param")?.toInt() ?: 100
        repeat(count) { index ->
            control.probe(5)
            withTimeout(15000) { control.snapshots.first { it.active } }
            withTimeout(15000) { control.snapshots.first { !it.active } }
            sharing.setEnabled(binding, false)
            delay(450)
            files.list(bindingId = binding)
            client.getStatus()
            sharing.setEnabled(binding, true)
            withTimeout(5000) { sharing.state.first { it.available } }
            if ((index + 1) % 10 == 0 || index == count - 1) {
                delay(300)
                control.probe(21)
                record("cycles=${index + 1} gatt=${index + 1}")
                delay(350)
            }
        }
    }

    private suspend fun restoreWifi(client: V1DeviceLinkClient) {
        repeat(2) {
            try {
                wifi(client, true)
                return
            } catch (_: IllegalStateException) {
                delay(1500)
            }
        }
        wifi(client, true)
    }

    private suspend fun NetworkControl.probe(id: Int, param: Int = 0) =
        write(NetworkProtocol.diagnostic(snapshots.value, id, param))

    private suspend fun wifi(client: V1DeviceLinkClient, enable: Boolean) {
        client.ackTerminalIfNeeded(client.getOperation())
        val id = if (enable) client.connectWifi() else client.disconnectWifi()
        withTimeout(45_000) {
            while (true) {
                delay(300)
                val result = client.getOperation() ?: continue
                check(result.operationId == id)
                if (result.phase == OperationPhase.ACTIVE) continue
                client.ackOperation(id)
                record("wifi enabled=$enable phase=${result.phase} status=${client.getStatus().state}")
                check(result.phase == OperationPhase.SUCCEEDED)
                break
            }
        }
    }

    private fun record(line: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("measurement", line) })
    }
}
