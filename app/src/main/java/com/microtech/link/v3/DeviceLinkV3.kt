package com.microtech.link.v3

import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Constants frozen by contracts/device_link/protocol.yaml. */
object V3Contract {
    const val VERSION = 3
    const val MIN_ATT_MTU = 247
    const val MAX_VALUE_BYTES = 244
    const val REQUEST_HEADER_BYTES = 3
    const val RESPONSE_HEADER_BYTES = 4
    const val EVENT_SEQUENCE = 0

    const val SERVICE_UUID = "8f2a8c10-65f6-4f44-9c04-9c4c2f7b6a31"
    const val COMMAND_RX_UUID = "8f2a8c11-65f6-4f44-9c04-9c4c2f7b6a31"
    const val EVENT_TX_UUID = "8f2a8c12-65f6-4f44-9c04-9c4c2f7b6a31"

    const val MAX_SSID_BYTES = 32
    const val MAX_PASSWORD_BYTES = 64
    const val MAX_FIRMWARE_VERSION_BYTES = 32
    const val MAX_SCAN_NETWORKS_PER_PAGE = 4

    const val GET_INFO = 1
    const val GET_STATUS = 2
    const val START_SCAN = 3
    const val GET_SCAN_PAGE = 4
    const val SET_CREDENTIALS = 5
    const val CONNECT = 6
    const val DISCONNECT = 7
    const val FORGET = 8
    const val SET_AUTO_CONNECT = 9
    const val WIFI_STATUS = 0xf0
}

enum class V3Status(val wireValue: Int) {
    OK(0),
    ACCEPTED(1),
    BUSY(2),
    INVALID_ARGUMENT(3),
    NOT_FOUND(4),
    UNAVAILABLE(5),
    STORAGE(6),
    INTERNAL(7),
    UNSUPPORTED(8)
    ;

    companion object {
        fun fromWire(value: Int): V3Status = entries.firstOrNull { it.wireValue == value }
            ?: throw V3CodecException("unknown status $value")
    }
}

enum class WifiSecurity(val wireValue: Int) {
    OPEN(1),
    PERSONAL(2)
    ;

    companion object {
        fun fromWire(value: Int): WifiSecurity = entries.firstOrNull { it.wireValue == value }
            ?: throw V3CodecException("unknown Wi-Fi security $value")
    }
}

enum class WifiState(val wireValue: Int) {
    UNAVAILABLE(1),
    IDLE(2),
    SCANNING(3),
    CONNECTING(4),
    OBTAINING_IP(5),
    CONNECTED(6),
    RETRY_WAIT(7),
    SUSPENDED(8)
    ;

    companion object {
        fun fromWire(value: Int): WifiState = entries.firstOrNull { it.wireValue == value }
            ?: throw V3CodecException("unknown Wi-Fi state $value")
    }
}

enum class WifiFailure(val wireValue: Int) {
    NONE(0),
    AUTHENTICATION(1),
    AP_NOT_FOUND(2),
    TIMEOUT(3),
    LINK_LOST(4),
    RADIO(5),
    STORAGE(6),
    INTERNAL(7)
    ;

    companion object {
        fun fromWire(value: Int): WifiFailure = entries.firstOrNull { it.wireValue == value }
            ?: throw V3CodecException("unknown Wi-Fi failure $value")
    }
}

data class V3Info(
    val protocolMajor: Int,
    val protocolMinor: Int,
    val firmwareVersion: String,
    val pairingWindowOpen: Boolean,
)

data class V3WifiStatus(
    val state: WifiState,
    val failure: WifiFailure,
    val ssid: ByteArray,
    val hasIpv4: Boolean,
    val profilePersisted: Boolean,
    val autoConnect: Boolean,
    val revision: Long,
) {
    init {
        require(ssid.size <= V3Contract.MAX_SSID_BYTES) { "SSID exceeds v3 limit" }
        require(revision in 0..0xffff_ffffL) { "revision outside u32" }
    }

    override fun equals(other: Any?): Boolean = other is V3WifiStatus &&
        state == other.state && failure == other.failure && ssid.contentEquals(other.ssid) &&
        hasIpv4 == other.hasIpv4 && profilePersisted == other.profilePersisted &&
        autoConnect == other.autoConnect && revision == other.revision

    override fun hashCode(): Int = 31 * state.hashCode() +
        31 * failure.hashCode() + ssid.contentHashCode() +
        31 * hasIpv4.hashCode() + 31 * profilePersisted.hashCode() +
        31 * autoConnect.hashCode() + revision.hashCode()
}

data class V3ScanNetwork(
    val ssid: ByteArray,
    val security: WifiSecurity,
    val rssiDbm: Int,
) {
    init {
        require(ssid.size <= V3Contract.MAX_SSID_BYTES) { "SSID exceeds v3 limit" }
        require(rssiDbm in -128..127) { "RSSI outside i8" }
    }

    override fun equals(other: Any?): Boolean = other is V3ScanNetwork &&
        ssid.contentEquals(other.ssid) && security == other.security && rssiDbm == other.rssiDbm

    override fun hashCode(): Int = 31 * ssid.contentHashCode() + 31 * security.hashCode() + rssiDbm
}

data class V3ScanPage(
    val generation: Long,
    val page: Int,
    val hasMore: Boolean,
    val networks: List<V3ScanNetwork>,
) {
    init {
        require(generation in 0..0xffff_ffffL) { "generation outside u32" }
        require(page in 0..255) { "page outside u8" }
        require(networks.size <= V3Contract.MAX_SCAN_NETWORKS_PER_PAGE) {
            "too many scan networks"
        }
    }
}

data class V3Packet(
    val opcode: Int,
    val sequence: Int,
    val status: V3Status,
    val payload: ByteArray,
    val event: Boolean = false,
) {
    init {
        require(opcode in 0..255 && sequence in 0..255) { "packet header outside u8" }
        require(payload.size <= V3Contract.MAX_VALUE_BYTES - V3Contract.RESPONSE_HEADER_BYTES) {
            "payload exceeds ATT value budget"
        }
    }
}

class V3CodecException(message: String) : IllegalArgumentException(message)

fun requireV3Mtu(negotiatedMtu: Int): Int {
    if (negotiatedMtu < V3Contract.MIN_ATT_MTU) {
        throw V3CodecException(
            "Device Link v3 requires ATT MTU ${V3Contract.MIN_ATT_MTU}, got $negotiatedMtu",
        )
    }
    return negotiatedMtu
}

private class Writer {
    private val bytes = ArrayList<Byte>()

    fun u8(value: Int) {
        require(value in 0..255) { "u8 outside range: $value" }
        bytes += value.toByte()
    }

    fun i8(value: Int) = u8(value and 0xff)

    fun u32(value: Long) {
        require(value in 0..0xffff_ffffL) { "u32 outside range: $value" }
        repeat(4) { index -> u8((value ushr (index * 8)).toInt()) }
    }

    fun bool(value: Boolean) = u8(if (value) 1 else 0)

    fun bytesU8(value: ByteArray, max: Int) {
        require(value.size <= max) { "byte field exceeds $max bytes" }
        u8(value.size)
        value.forEach { bytes += it }
    }

    fun stringU8(value: String, max: Int) {
        val encoded = value.toByteArray(StandardCharsets.UTF_8)
        bytesU8(encoded, max)
    }

    fun finish(): ByteArray = bytes.toByteArray()
}

private class Reader(private val bytes: ByteArray) {
    private var offset = 0

    fun u8(): Int = take(1)[0].toInt() and 0xff

    fun i8(): Int = take(1)[0].toInt()

    fun u32(): Long {
        var result = 0L
        repeat(4) { index -> result = result or (u8().toLong() shl (index * 8)) }
        return result
    }

    fun bool(): Boolean = when (val value = u8()) {
        0 -> false
        1 -> true
        else -> throw V3CodecException("invalid bool $value")
    }

    fun bytesU8(max: Int): ByteArray {
        val length = u8()
        if (length > max) throw V3CodecException("byte field exceeds $max bytes")
        return take(length)
    }

    fun stringU8(max: Int): String {
        val raw = bytesU8(max)
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(raw)).toString()
        } catch (_: CharacterCodingException) {
            throw V3CodecException("invalid UTF-8 string")
        }
    }

    fun requireEnd() {
        if (offset != bytes.size) {
            throw V3CodecException("trailing payload bytes: ${bytes.size - offset}")
        }
    }

    private fun take(length: Int): ByteArray {
        if (length < 0 || offset + length > bytes.size) {
            throw V3CodecException("truncated packet")
        }
        return bytes.copyOfRange(offset, offset + length).also { offset += length }
    }
}

object V3Codec {
    fun encodeRequest(opcode: Int, sequence: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(opcode in 1..255) { "opcode outside range" }
        require(sequence in 1..255) { "request sequence must be nonzero" }
        require(payload.size <= V3Contract.MAX_VALUE_BYTES - V3Contract.REQUEST_HEADER_BYTES) {
            "request exceeds ATT value budget"
        }
        return byteArrayOf(V3Contract.VERSION.toByte(), opcode.toByte(), sequence.toByte()) + payload
    }

    fun decodeResponse(raw: ByteArray, expectedOpcode: Int? = null, expectedSequence: Int? = null): V3Packet {
        if (raw.size < V3Contract.RESPONSE_HEADER_BYTES || raw.size > V3Contract.MAX_VALUE_BYTES) {
            throw V3CodecException("response length outside v3 bounds")
        }
        val version = raw[0].toInt() and 0xff
        val opcode = raw[1].toInt() and 0xff
        val sequence = raw[2].toInt() and 0xff
        if (version != V3Contract.VERSION) throw V3CodecException("unsupported protocol version $version")
        expectedOpcode?.let { if (opcode != it) throw V3CodecException("opcode mismatch") }
        expectedSequence?.let { if (sequence != it) throw V3CodecException("sequence mismatch") }
        val status = V3Status.fromWire(raw[3].toInt() and 0xff)
        val event = opcode == V3Contract.WIFI_STATUS && sequence == V3Contract.EVENT_SEQUENCE
        if (opcode == V3Contract.WIFI_STATUS && !event) {
            throw V3CodecException("Wi-Fi status event sequence must be zero")
        }
        if (event && status != V3Status.OK) {
            throw V3CodecException("Wi-Fi status event must have OK status")
        }
        return V3Packet(opcode, sequence, status, raw.copyOfRange(4, raw.size), event)
    }

    fun encodeGetInfoRequest(sequence: Int) = encodeRequest(V3Contract.GET_INFO, sequence)

    fun encodeGetStatusRequest(sequence: Int) = encodeRequest(V3Contract.GET_STATUS, sequence)

    fun encodeStartScanRequest(sequence: Int, forceRefresh: Boolean): ByteArray =
        encodeRequest(V3Contract.START_SCAN, sequence, Writer().apply { bool(forceRefresh) }.finish())

    fun encodeScanPageRequest(sequence: Int, generation: Long, page: Int): ByteArray =
        encodeRequest(V3Contract.GET_SCAN_PAGE, sequence, Writer().apply {
            u32(generation)
            u8(page)
        }.finish())

    fun encodeSetCredentialsRequest(
        sequence: Int,
        ssid: ByteArray,
        password: ByteArray,
        security: WifiSecurity,
        autoConnect: Boolean,
    ): ByteArray = encodeRequest(V3Contract.SET_CREDENTIALS, sequence, Writer().apply {
        bytesU8(ssid, V3Contract.MAX_SSID_BYTES)
        bytesU8(password, V3Contract.MAX_PASSWORD_BYTES)
        u8(security.wireValue)
        bool(autoConnect)
    }.finish())

    fun encodeSimpleRequest(sequence: Int, opcode: Int): ByteArray = encodeRequest(opcode, sequence)

    fun encodeSetAutoConnectRequest(sequence: Int, enabled: Boolean): ByteArray =
        encodeRequest(V3Contract.SET_AUTO_CONNECT, sequence, Writer().apply { bool(enabled) }.finish())

    fun decodeInfo(packet: V3Packet): V3Info {
        requirePacket(packet, V3Contract.GET_INFO)
        requireOk(packet)
        val reader = Reader(packet.payload)
        val protocolMajor = reader.u8()
        val protocolMinor = reader.u8()
        if (protocolMajor != V3Contract.VERSION) {
            throw V3CodecException("unsupported payload protocol major $protocolMajor")
        }
        return V3Info(protocolMajor, protocolMinor, reader.stringU8(V3Contract.MAX_FIRMWARE_VERSION_BYTES), reader.bool())
            .also { reader.requireEnd() }
    }

    fun decodeWifiStatus(packet: V3Packet): V3WifiStatus {
        if (packet.opcode != V3Contract.GET_STATUS && packet.opcode != V3Contract.WIFI_STATUS) {
            throw V3CodecException("not a Wi-Fi status packet")
        }
        requireOk(packet)
        if (packet.opcode == V3Contract.WIFI_STATUS &&
            (!packet.event || packet.sequence != V3Contract.EVENT_SEQUENCE)
        ) {
            throw V3CodecException("invalid Wi-Fi status event identity")
        }
        val reader = Reader(packet.payload)
        val status = V3WifiStatus(
            state = WifiState.fromWire(reader.u8()),
            failure = WifiFailure.fromWire(reader.u8()),
            ssid = reader.bytesU8(V3Contract.MAX_SSID_BYTES),
            hasIpv4 = reader.bool(),
            profilePersisted = reader.bool(),
            autoConnect = reader.bool(),
            revision = reader.u32(),
        )
        reader.requireEnd()
        return status
    }

    fun decodeScanPage(packet: V3Packet): V3ScanPage {
        requirePacket(packet, V3Contract.GET_SCAN_PAGE)
        requireOk(packet)
        val reader = Reader(packet.payload)
        val generation = reader.u32()
        val page = reader.u8()
        val hasMore = reader.bool()
        val count = reader.u8()
        if (count > V3Contract.MAX_SCAN_NETWORKS_PER_PAGE) {
            throw V3CodecException("scan page contains $count networks")
        }
        val networks = List(count) {
            V3ScanNetwork(
                ssid = reader.bytesU8(V3Contract.MAX_SSID_BYTES),
                security = WifiSecurity.fromWire(reader.u8()),
                rssiDbm = reader.i8(),
            )
        }
        reader.requireEnd()
        return V3ScanPage(generation, page, hasMore, networks)
    }

    private fun requirePacket(packet: V3Packet, opcode: Int) {
        if (packet.opcode != opcode || packet.event) throw V3CodecException("unexpected packet opcode")
    }

    private fun requireOk(packet: V3Packet) {
        if (packet.status != V3Status.OK) throw V3CodecException("payload requires OK status")
    }
}

sealed interface V3TransportEvent {
    data object Connected : V3TransportEvent
    data object Disconnected : V3TransportEvent
    data class PairingRequired(val passkey: Int?) : V3TransportEvent
    data class PacketReceived(val packet: V3Packet) : V3TransportEvent
}

/** BLE adapter boundary. Implementations move complete ATT values only. */
interface V3Transport : AutoCloseable {
    val events: Flow<V3TransportEvent>
    suspend fun connect()
    suspend fun exchange(request: ByteArray): ByteArray
    suspend fun disconnect()
    override fun close() {}
}

class V3RemoteException(
    val status: V3Status,
    val opcode: Int,
    message: String = "Device Link v3 command failed with $status",
) : Exception(message)

/** Small command client: one connection, one in-flight command, no job IDs. */
class V3DeviceLinkClient(
    private val transport: V3Transport,
) : AutoCloseable {
    private val mutex = Mutex()
    val events: Flow<V3TransportEvent> = transport.events
    private var nextSequence = 1
    private var connected = false

    suspend fun connect() = mutex.withLock {
        if (!connected) {
            transport.connect()
            connected = true
            nextSequence = 1
        }
    }

    suspend fun getInfo(): V3Info = request(V3Contract.GET_INFO, V3Status.OK) { sequence ->
        V3Codec.encodeGetInfoRequest(sequence)
    }.let(V3Codec::decodeInfo)

    suspend fun getStatus(): V3WifiStatus = request(V3Contract.GET_STATUS, V3Status.OK) { sequence ->
        V3Codec.encodeGetStatusRequest(sequence)
    }.let(V3Codec::decodeWifiStatus)

    suspend fun startScan(forceRefresh: Boolean = false): V3Status =
        request(V3Contract.START_SCAN, V3Status.ACCEPTED) { sequence ->
            V3Codec.encodeStartScanRequest(sequence, forceRefresh)
        }.status

    suspend fun getScanPage(generation: Long, page: Int): V3ScanPage =
        request(V3Contract.GET_SCAN_PAGE, V3Status.OK) { sequence ->
            V3Codec.encodeScanPageRequest(sequence, generation, page)
        }.let(V3Codec::decodeScanPage)

    suspend fun setCredentials(
        ssid: ByteArray,
        password: ByteArray,
        security: WifiSecurity,
        autoConnect: Boolean,
    ): V3Status = request(V3Contract.SET_CREDENTIALS, V3Status.ACCEPTED) { sequence ->
        V3Codec.encodeSetCredentialsRequest(sequence, ssid, password, security, autoConnect)
    }.status

    suspend fun connectWifi(): V3Status = request(V3Contract.CONNECT, V3Status.ACCEPTED) { sequence ->
        V3Codec.encodeSimpleRequest(sequence, V3Contract.CONNECT)
    }.status

    suspend fun disconnectWifi(): V3Status = request(V3Contract.DISCONNECT, V3Status.ACCEPTED) { sequence ->
        V3Codec.encodeSimpleRequest(sequence, V3Contract.DISCONNECT)
    }.status

    suspend fun forget(): V3Status = request(V3Contract.FORGET, V3Status.ACCEPTED) { sequence ->
        V3Codec.encodeSimpleRequest(sequence, V3Contract.FORGET)
    }.status

    suspend fun setAutoConnect(enabled: Boolean): V3Status =
        request(V3Contract.SET_AUTO_CONNECT, V3Status.ACCEPTED) { sequence ->
            V3Codec.encodeSetAutoConnectRequest(sequence, enabled)
        }.status

    suspend fun disconnect() = mutex.withLock {
        if (connected) {
            connected = false
            try {
                transport.disconnect()
            } catch (_: Throwable) {
                // A disconnect is best effort; the next command creates a fresh link.
            }
        }
    }

    override fun close() {
        connected = false
        transport.close()
    }

    private suspend fun request(
        opcode: Int,
        expectedStatus: V3Status,
        encoder: (Int) -> ByteArray,
    ): V3Packet = mutex.withLock {
        if (!connected) {
            transport.connect()
            connected = true
            nextSequence = 1
        }
        val sequence = nextSequence
        nextSequence = if (nextSequence == 255) 1 else nextSequence + 1
        val request = encoder(sequence)
        val rawResponse = try {
            transport.exchange(request)
        } catch (error: Throwable) {
            retireConnection()
            throw error
        } finally {
            request.fill(0)
        }
        val packet = try {
            V3Codec.decodeResponse(rawResponse, expectedOpcode = opcode, expectedSequence = sequence)
        } catch (error: Throwable) {
            retireConnection()
            throw error
        }
        if (packet.status != expectedStatus) {
            throw V3RemoteException(packet.status, opcode)
        }
        packet
    }

    private suspend fun retireConnection() {
        connected = false
        try {
            transport.disconnect()
        } catch (_: Throwable) {
            // The failed link is already unusable; the next call will retry connect.
        }
    }
}
