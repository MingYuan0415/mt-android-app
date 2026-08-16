package com.microtech.link

import com.microtech.link.security.Security2
import com.microtech.link.security.Security2Exception
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class LinkSession(
    private val transport: LinkTransport,
) : AutoCloseable {
    private val mutex = Mutex()
    private val stateLock = Any()
    private var security: Security2? = null
    private var sessionGeneration = 0L
    private val requestIds = SessionRequestIds()

    suspend fun bootstrap(password: ByteArray) = mutex.withLock {
        require(password.isNotEmpty()) { "SRP password must not be empty" }
        /* The session owns its copy of the password: the caller's buffer is
         * untouched, and this copy is zeroed on every exit path so the SRP
         * secret cannot outlive the handshake. */
        val passwordCopy = password.copyOf()
        try {
            bootstrapLocked(passwordCopy)
        } finally {
            passwordCopy.fill(0)
        }
    }

    private suspend fun bootstrapLocked(password: ByteArray) {
        val bootstrapGeneration = replaceSession(resetRequestIds = true)
        val candidate = Security2(
            LinkConstants.SECURITY_USERNAME.toByteArray(Charsets.US_ASCII),
            password,
            LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION,
        )
        var previous: ByteArray? = null
        try {
            while (true) {
                ensureGenerationActive(bootstrapGeneration)
                val request = candidate.getNextRequestInSession(previous)
                previous?.fill(0)
                previous = null
                if (request == null) break
                ensureGenerationActive(bootstrapGeneration)
                val wireRequest = handshakeFramed(request)
                val response = try {
                    transport.exchange(LinkChannel.SESSION, wireRequest)
                } finally {
                    request.fill(0)
                    wireRequest.fill(0)
                }
                val responseBody = try {
                    unframed(response)
                } finally {
                    response.fill(0)
                }
                try {
                    if (responseBody.type != LinkConstants.TRANSPORT_HANDSHAKE) {
                        throw LinkException.Protocol("unexpected transport type in handshake response")
                    }
                    previous = responseBody.payload.copyOf()
                } finally {
                    responseBody.payload.fill(0)
                }
            }
            synchronized(stateLock) {
                if (sessionGeneration != bootstrapGeneration) {
                    candidate.close()
                    throw LinkException.InvalidWire("Security 2 session closed during bootstrap")
                }
                security = candidate
            }
        } catch (error: Throwable) {
            candidate.close()
            throw classifiedSecurityFailure("Security 2 bootstrap failed", error)
        } finally {
            previous?.fill(0)
        }
    }

    suspend fun request(channel: LinkChannel, plaintext: ByteArray): ByteArray = mutex.withLock {
        val active = captureActiveSession()
        try {
            val ciphertext = active.security.encrypt(plaintext)
                ?: throw LinkException.InvalidWire("Security 2 encryption failed")
            val wireRequest = framed(ciphertext)
            val response = try {
                ensureSessionActive(active)
                transport.exchange(channel, wireRequest)
            } finally {
                ciphertext.fill(0)
                wireRequest.fill(0)
            }
            val responseBody = try {
                unframed(response)
            } finally {
                response.fill(0)
            }
            try {
                if (responseBody.type != LinkConstants.TRANSPORT_ENCRYPTED) {
                    throw LinkException.Protocol("unexpected transport type in response")
                }
                ensureSessionActive(active)
                val plaintextResponse = active.security.decrypt(responseBody.payload)
                    ?: throw LinkException.InvalidWire("Security 2 decryption failed")
                try {
                    ensureSessionActive(active)
                    plaintextResponse
                } catch (error: Throwable) {
                    plaintextResponse.fill(0)
                    throw error
                }
            } finally {
                responseBody.payload.fill(0)
            }
        } catch (error: Throwable) {
            replaceSession()
            throw classifiedSecurityFailure("Security 2 request failed", error)
        }
    }

    override fun close() {
        replaceSession()
    }

    fun nextRequestId(): Long = synchronized(stateLock) {
        if (security == null) {
            throw LinkException.InvalidWire("Security 2 session is not established")
        }
        val requestId = requestIds.nextOrNull()
        if (requestId == null) {
            replaceSession()
            throw LinkException.SessionExhausted(
                "request id space exhausted; a new session is required",
            )
        }
        requestId
    }

    private fun replaceSession(resetRequestIds: Boolean = false): Long = synchronized(stateLock) {
        sessionGeneration++
        val active = security
        security = null
        active?.close()
        if (resetRequestIds) {
            requestIds.reset()
        }
        sessionGeneration
    }

    private fun ensureGenerationActive(expectedGeneration: Long) {
        synchronized(stateLock) {
            if (sessionGeneration != expectedGeneration) {
                throw LinkException.InvalidWire("Security 2 session was closed")
            }
        }
    }

    private fun captureActiveSession(): ActiveSession = synchronized(stateLock) {
        ActiveSession(
            security = security
                ?: throw LinkException.InvalidWire("Security 2 session is not established"),
            generation = sessionGeneration,
        )
    }

    private fun ensureSessionActive(expected: ActiveSession) {
        synchronized(stateLock) {
            if (sessionGeneration != expected.generation || security !== expected.security) {
                throw LinkException.InvalidWire("Security 2 session was closed")
            }
        }
    }

    private fun framed(payload: ByteArray): ByteArray =
        byteArrayOf(LinkConstants.TRANSPORT_ENCRYPTED.toByte()) + payload

    private fun handshakeFramed(payload: ByteArray): ByteArray =
        byteArrayOf(LinkConstants.TRANSPORT_HANDSHAKE.toByte()) + payload

    private fun unframed(wire: ByteArray): TransportBody {
        if (wire.isEmpty()) {
            throw LinkException.Protocol("empty transport message")
        }
        return TransportBody(wire[0].toInt() and 0xff, wire.copyOfRange(1, wire.size))
    }

    private data class TransportBody(val type: Int, val payload: ByteArray)

    private data class ActiveSession(val security: Security2, val generation: Long)

    private fun classifiedSecurityFailure(message: String, error: Throwable): Throwable = when (error) {
        is CancellationException -> error
        is LinkException -> error
        is Security2Exception -> when (error.kind) {
            Security2Exception.Kind.AUTHENTICATION -> LinkException.Authentication(message, error)
            Security2Exception.Kind.PROTOCOL -> LinkException.Protocol(message, error)
            Security2Exception.Kind.SESSION -> LinkException.Internal(message, error)
        }
        else -> LinkException.Internal(message, error)
    }
}

/**
 * Call ids are contiguous within one connection generation and Security 2
 * epoch, beginning at 1. A new epoch (new Cmd0) restarts at 1. The id space
 * is uint32; exhaustion forces a new session.
 */
internal class SessionRequestIds(private val maxId: Long = 0xffffffffL) {
    private var next = 1L
    private var exhausted = true

    fun reset() {
        next = 1L
        exhausted = false
    }

    fun nextOrNull(): Long? {
        if (exhausted) return null
        val value = next
        if (value > maxId) {
            exhausted = true
            return null
        }
        next = value + 1L
        return value
    }
}
