package com.microtech.link

import com.microtech.link.contract.v1.PublicLinkState
import kotlinx.coroutines.flow.Flow

enum class LinkChannel {
    SESSION,
    CONTROL,
}

data class LinkTransportInfo(
    val bootId: Long,
    val negotiatedMtu: Int,
)

enum class LinkConnectionPhase {
    DISCOVERING,
    CONNECTING,
    NEGOTIATING,
    PAIRING,
}

sealed interface LinkTransportEvent {
    data class ConnectionPhaseChanged(val phase: LinkConnectionPhase) : LinkTransportEvent
    data class PublicStateChanged(val state: PublicLinkState) : LinkTransportEvent
    data object Connected : LinkTransportEvent
    /** Emitted only when the active peer disconnects the current generation. */
    data object Disconnected : LinkTransportEvent
}

interface LinkTransport {
    val events: Flow<LinkTransportEvent>

    suspend fun connect(): LinkTransportInfo

    suspend fun readPublicState(): PublicLinkState

    suspend fun exchange(channel: LinkChannel, wire: ByteArray): ByteArray

    fun rejectCurrentCandidate()

    fun disconnect()
}
