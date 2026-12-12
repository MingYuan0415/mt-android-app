package com.microtech.link.ble

import com.microtech.link.v1.V1ConnectionIdentity
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1TransportEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Reliable broadcast hub with latest-only coalescing for WIFI_STATUS events. */
internal class TransportEventHub(
    private val onOverflow: (V1TransportEvent) -> Unit = {},
) {
    private companion object {
        const val MAX_QUEUED_EVENTS = 256
    }

    private class Subscriber {
        val signal = Channel<Unit>(Channel.CONFLATED)
        val queue = ArrayDeque<V1TransportEvent>()
        val emergency = ArrayDeque<V1TransportEvent>(1)
    }

    private val lock = Any()
    private val subscribers = LinkedHashSet<Subscriber>()
    private val pending = ArrayDeque<V1TransportEvent>()
    private var pendingWifi: V1TransportEvent? = null
    private var pendingEmergency: V1TransportEvent? = null
    private var closed = false
    private var overflowConnection: V1ConnectionIdentity? = null
    private val overflowedConnections = LinkedHashSet<V1ConnectionIdentity>()

    val events: Flow<V1TransportEvent> = flow {
        val subscriber = Subscriber()
        synchronized(lock) {
            subscriber.queue.addAll(pending)
            pendingWifi?.let { subscriber.queue.addLast(it) }
            pendingEmergency?.let { subscriber.emergency.addLast(it) }
            pending.clear()
            pendingWifi = null
            pendingEmergency = null
            if (closed) {
                subscriber.signal.close()
            } else {
                subscribers += subscriber
            }
        }
        if (subscriber.queue.isNotEmpty() || subscriber.emergency.isNotEmpty()) {
            subscriber.signal.trySend(Unit)
        }
        try {
            while (true) {
                val event = receiveNext(subscriber) ?: break
                emit(event)
            }
        } finally {
            synchronized(lock) { subscribers -= subscriber }
            subscriber.signal.close()
        }
    }

    fun emit(event: V1TransportEvent) {
        var rejected: V1TransportEvent? = null
        val targets = synchronized(lock) {
            if (closed) return@synchronized emptyList<Subscriber>()
            val overflowed = overflowConnection
            if (overflowed != null) {
                if (event is V1TransportEvent.Disconnected &&
                    event.connection == overflowed &&
                    event.reason == V1DisconnectReason.EVENT_OVERFLOW
                ) {
                    if (pendingWifi?.connection == event.connection) pendingWifi = null
                    if (subscribers.isEmpty()) pendingEmergency = event
                    else subscribers.forEach {
                        it.queue.removeAll { queued ->
                            queued.isWifiStatusEvent() && queued.connection == event.connection
                        }
                        if (it.emergency.isEmpty()) it.emergency.addLast(event)
                    }
                    overflowConnection = null
                    return@synchronized subscribers.toList()
                }
                if (event.connection == overflowed) return@synchronized emptyList<Subscriber>()
            }
            if (event.connection in overflowedConnections) return@synchronized emptyList<Subscriber>()
            if (event is V1TransportEvent.Disconnected) {
                if (pendingWifi?.connection == event.connection) pendingWifi = null
            }
            if (subscribers.isEmpty()) {
                if (event.isWifiStatusEvent()) {
                    pendingWifi = event
                } else if (pending.size < MAX_QUEUED_EVENTS) {
                    pending.addLast(event)
                } else {
                    overflowConnection = event.connection
                    rememberOverflowed(event.connection)
                    rejected = event
                }
                return@synchronized emptyList<Subscriber>()
            }
            val targets = subscribers.toList()
            if (!event.isWifiStatusEvent() && targets.any { it.queue.size >= MAX_QUEUED_EVENTS }) {
                overflowConnection = event.connection
                rememberOverflowed(event.connection)
                rejected = event
                return@synchronized emptyList<Subscriber>()
            }
            targets.onEach { subscriber ->
                if (event.isWifiStatusEvent()) {
                    subscriber.queue.removeAll {
                        it.isWifiStatusEvent() && it.connection == event.connection
                    }
                } else if (event is V1TransportEvent.Disconnected) {
                    subscriber.queue.removeAll {
                        it.isWifiStatusEvent() && it.connection == event.connection
                    }
                }
                subscriber.queue.addLast(event)
            }
        }
        if (rejected != null) {
            onOverflow(checkNotNull(rejected))
            return
        }
        targets.forEach { it.signal.trySend(Unit) }
    }

    fun close() {
        val targets = synchronized(lock) {
            if (closed) return
            closed = true
            overflowedConnections.clear()
            subscribers.toList()
        }
        targets.forEach { it.signal.close() }
    }

    private fun V1TransportEvent.isWifiStatusEvent(): Boolean =
        this is V1TransportEvent.PacketReceived && packet.event &&
            packet.requestId == V1Contract.WIFI_STATUS

    private fun rememberOverflowed(connection: V1ConnectionIdentity) {
        overflowedConnections += connection
        if (overflowedConnections.size > 32) {
            overflowedConnections.remove(overflowedConnections.first())
        }
    }

    private suspend fun receiveNext(subscriber: Subscriber): V1TransportEvent? {
        while (true) {
            synchronized(lock) {
                if (subscriber.queue.isNotEmpty()) return subscriber.queue.removeFirst()
                if (subscriber.emergency.isNotEmpty()) return subscriber.emergency.removeFirst()
                if (closed) return null
            }
            if (subscriber.signal.receiveCatching().isClosed) {
                synchronized(lock) {
                    if (subscriber.queue.isEmpty() && subscriber.emergency.isEmpty()) return null
                }
            }
        }
    }
}
