package com.microtech.link

import com.microtech.link.wire.LinkState
import kotlinx.coroutines.flow.Flow

enum class LinkChannel {
    SESSION,
    CONTROL,
}

data class LinkTransportInfo(
    val bootId: Long,
    val negotiatedMtu: Int,
    /** The matched public-discovery instance id, when the connection was
     * established through an any-public scan. */
    val publicInstanceId: Int? = null,
)

enum class LinkConnectionPhase {
    DISCOVERING,
    CONNECTING,
    NEGOTIATING,
    PAIRING,
}

sealed interface LinkTransportEvent {
    data class ConnectionPhaseChanged(val phase: LinkConnectionPhase) : LinkTransportEvent
    data class PublicStateChanged(val state: LinkState) : LinkTransportEvent
    data object Connected : LinkTransportEvent
    /** Emitted only when the active peer disconnects the current generation. */
    data object Disconnected : LinkTransportEvent
}

interface LinkTransport {
    val events: Flow<LinkTransportEvent>

    suspend fun connect(): LinkTransportInfo

    suspend fun readPublicState(): LinkState

    /**
     * Enables link_state notifications. Only call once the session is
     * authorized: the profile freezes `notify_admission: authorized` for
     * `link_state` (gatt.md), so a candidate session must not subscribe.
     * Notifications are a hint; reading `link_state` stays authoritative.
     */
    suspend fun subscribeLinkState()

    suspend fun exchange(channel: LinkChannel, wire: ByteArray): ByteArray

    fun rejectCurrentCandidate()

    fun disconnect()
}
