package com.microtech.link.wifi

import com.microtech.link.LinkChannel
import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkSession
import com.microtech.link.LinkTransport
import com.microtech.link.storage.BindingJournal
import com.microtech.link.storage.BindingJournalState
import com.microtech.link.storage.BindingJournalStore
import com.microtech.link.storage.CredentialVault
import com.microtech.link.tlv.GetScanResultsRequest
import com.microtech.link.tlv.LinkError
import com.microtech.link.tlv.Manifest
import com.microtech.link.tlv.OperationAccepted
import com.microtech.link.tlv.OperationRequest
import com.microtech.link.tlv.OperationState
import com.microtech.link.tlv.OperationStatus
import com.microtech.link.tlv.ScanResults
import com.microtech.link.tlv.SetAutoConnectRequest
import com.microtech.link.tlv.SetCredentialsRequest
import com.microtech.link.tlv.StartScanRequest
import com.microtech.link.tlv.WifiCredentials
import com.microtech.link.tlv.WifiSecurity
import com.microtech.link.tlv.WifiStatus
import com.microtech.link.wire.LinkWire
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A valid remote non-OK response (empty body); the session stays usable. */
class WifiRemoteException(
    val status: LinkError,
    message: String,
) : LinkException.Protocol(message)

/**
 * Wi-Fi v1 domain client over the authorized control channel. The domain is
 * enabled only when the runtime manifest publishes it; each method is gated
 * against the exact advertised method set. Asynchronous methods return a
 * Core `OperationAccepted` and the terminal result is retrieved through
 * `GetOperation` polling. Wi-Fi writes are intentionally silent on the
 * device after `wifi.write` is granted.
 *
 * Library-level implementation: this client is fully exercised by unit
 * tests but is not yet wired into the application UI (the current milestone
 * covers binding, recovery, and snapshot only).
 *
 * The whole exchange transaction (connection establishment, call-id
 * allocation, request, response) is serialized so call ids stay contiguous
 * within the Security 2 epoch. A malformed local parse or a typed decode
 * failure retires the cached connection so the next call reconnects; a valid
 * remote non-OK status does not. `close()` marks the client closed and tears
 * down any published connection; an in-flight setup notices the closed flag
 * and cleans up its own resources.
 */
class WifiClient(
    private val transportFactory: () -> LinkTransport,
    private val vault: CredentialVault,
    private val journalStore: BindingJournalStore,
    private val operationPollIntervalMillis: Long = 1_000L,
    /** Kept below the device-side 60 s half-open terminal retention window
     * (operations.md) so the final poll cannot race a record expiry. */
    private val operationDeadlineMillis: Long = 55_000L,
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    init {
        require(operationPollIntervalMillis > 0) { "operation poll interval must be positive" }
        require(operationDeadlineMillis > 0) { "operation deadline must be positive" }
    }

    private val mutex = Mutex()
    private val connectionLock = Any()
    private var transport: LinkTransport? = null
    private var session: LinkSession? = null
    private var bootId = 0L

    @Volatile
    private var wifiMethods: Set<Int> = emptySet()

    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    val enabled: Boolean get() = wifiMethods.isNotEmpty()

    /** Test-only seed; production capability state is manifest-derived. */
    internal fun setEnabledMethods(methods: Set<Int>) {
        wifiMethods = methods.toSet()
    }

    suspend fun status(): WifiStatus = exchangeOk(1, ByteArray(0), WifiStatus::decode)

    suspend fun startScan(forceRefresh: Boolean = false): OperationAccepted =
        accepted(2, StartScanRequest.encode(StartScanRequest(forceRefresh)))

    suspend fun scanResults(generation: Long, page: Int): ScanResults =
        exchangeOk(3, GetScanResultsRequest.encode(GetScanResultsRequest(generation, page)), ScanResults::decode)

    suspend fun setCredentials(
        ssid: ByteArray,
        password: ByteArray,
        security: WifiSecurity,
        clientSyncId: Long,
        autoConnect: Boolean,
    ): OperationAccepted {
        /* Copy the caller's password so this client owns the cleartext
         * lifetime; the copy and the wire body are zeroed on every path. */
        val passwordCopy = password.copyOf()
        val body = try {
            SetCredentialsRequest.encode(
                SetCredentialsRequest(
                    WifiCredentials(ssid, passwordCopy, security),
                    clientSyncId,
                    autoConnect,
                ),
            )
        } catch (error: LinkException.InvalidCredentials) {
            throw WifiRemoteException(LinkError.INVALID_ARGUMENT, error.message ?: "invalid wifi credentials")
        } finally {
            passwordCopy.fill(0)
        }
        return try {
            accepted(4, body)
        } finally {
            body.fill(0)
        }
    }

    suspend fun disconnect(): OperationAccepted = accepted(5, ByteArray(0))

    suspend fun reconnectSaved(): OperationAccepted = accepted(6, ByteArray(0))

    suspend fun forgetSaved(): OperationAccepted = accepted(7, ByteArray(0))

    suspend fun setAutoConnect(enabled: Boolean): OperationAccepted =
        accepted(8, SetAutoConnectRequest.encode(SetAutoConnectRequest(enabled)))

    suspend fun operation(operationId: Long): OperationStatus {
        val status = coreExchangeOk(
            LinkConstants.METHOD_GET_OPERATION,
            OperationRequest.encode(OperationRequest(operationId)),
        ) { body ->
            val decoded = OperationStatus.decode(body)
            validateOperationIdentity(decoded, operationId)
            decoded
        }
        verifyIfTerminal(status)
        return status
    }

    suspend fun cancelOperation(operationId: Long): OperationStatus {
        val status = coreExchangeOk(
            LinkConstants.METHOD_CANCEL_OPERATION,
            OperationRequest.encode(OperationRequest(operationId)),
        ) { body ->
            val decoded = OperationStatus.decode(body)
            validateOperationIdentity(decoded, operationId)
            decoded
        }
        verifyIfTerminal(status)
        return status
    }

    /** Polls until the operation is terminal; a `SUCCEEDED` result payload is
     * decoded with the declared `wifi.v1.WifiStatus` result type. */
    suspend fun awaitWifiResult(operationId: Long): WifiStatus? {
        val terminal = awaitTerminal(operationId)
        try {
            validateOperationIdentity(terminal, operationId)
        } catch (error: Throwable) {
            mutex.withLock { clearConnectionLocked() }
            throw error
        }
        if (terminal.state != OperationState.SUCCEEDED) {
            throw LinkException.Protocol("wifi operation failed with ${terminal.error}")
        }
        return when (terminal.methodId) {
            /* start_scan declares core.v2.Empty as its operation result and
             * must carry no payload. */
            2 -> {
                if (terminal.resultPayload != null) {
                    mutex.withLock { clearConnectionLocked() }
                    throw LinkException.Protocol("start_scan must not carry a result payload")
                }
                null
            }
            /* set_credentials, disconnect, reconnect_saved, forget_saved and
             * set_auto_connect declare wifi.v1.WifiStatus as the result. */
            4, 5, 6, 7, 8 -> {
                val payload = terminal.resultPayload
                    ?: run {
                        mutex.withLock { clearConnectionLocked() }
                        throw LinkException.Protocol("wifi operation result payload is missing")
                    }
                try {
                    WifiStatus.decode(payload)
                } catch (error: Throwable) {
                    mutex.withLock { clearConnectionLocked() }
                    throw error
                }
            }
            else -> throw LinkException.Protocol(
                "unexpected wifi operation method ${terminal.methodId}",
            )
        }
    }

    private suspend fun awaitTerminal(operationId: Long): OperationStatus {
        val deadline = monotonicClock() + operationDeadlineMillis
        while (true) {
            /* Check the deadline before and after every poll so the hard
             * timeout applies to both the request and the response. */
            if (monotonicClock() >= deadline) {
                throw LinkException.Protocol("wifi operation did not finish in time")
            }
            val status = try {
                operation(operationId)
            } catch (error: WifiRemoteException) {
                if (error.status == LinkError.NOT_FOUND) {
                    /* The record expired or was never there: polling can
                     * never observe it. Retire the session and surface the
                     * documented NOT_FOUND semantics. */
                    mutex.withLock { clearConnectionLocked() }
                    throw LinkException.Protocol(
                        "wifi operation record was lost (NOT_FOUND)",
                        error,
                    )
                }
                throw error
            }
            if (monotonicClock() >= deadline) {
                throw LinkException.Protocol("wifi operation did not finish in time")
            }
            when (status.state) {
                OperationState.PENDING, OperationState.RUNNING -> {
                    val remaining = deadline - monotonicClock()
                    if (remaining <= 0) {
                        throw LinkException.Protocol("wifi operation did not finish in time")
                    }
                    delay(minOf(operationPollIntervalMillis, remaining))
                }
                else -> return status
            }
        }
    }

    /** The contract requires a link-state read after every operation
     * completion; direct terminal APIs must perform it too. */
    private suspend fun verifyIfTerminal(status: OperationStatus) {
        if (status.state != OperationState.PENDING && status.state != OperationState.RUNNING) {
            verifyPostOperationState()
        }
    }

    /** Operation identity is boot-scoped and includes domain and method. */
    private fun validateOperationIdentity(status: OperationStatus, operationId: Long) {
        if (status.operationId != operationId) {
            throw LinkException.Protocol("operation id mismatch in get_operation response")
        }
        if (status.domainId != LinkConstants.WIFI_DOMAIN_ID ||
            status.methodId !in WIFI_ASYNC_METHODS
        ) {
            throw LinkException.Protocol(
                "operation identity does not match a wifi domain operation",
            )
        }
    }

    /** After an operation completes the client must read the link state and
     * verify the session is still healthy (docs/consumers/README.md). */
    private suspend fun verifyPostOperationState() = mutex.withLock {
        val (activeTransport, activeBootId) = synchronized(connectionLock) {
            val t = transport
            if (t != null && bootId != 0L) t to bootId else null
        } ?: return@withLock
        val state = try {
            activeTransport.readPublicState()
        } catch (error: Throwable) {
            /* A failed state read means the connection health is unknown. */
            clearConnectionLocked()
            throw error
        }
        if (state.error || !state.authorized || state.bootId != activeBootId) {
            clearConnectionLocked()
            throw LinkException.Protocol(
                "device state is unhealthy after operation completion",
            )
        }
    }

    private suspend fun accepted(methodId: Int, body: ByteArray): OperationAccepted =
        exchangeOk(methodId, body, OperationAccepted::decode)

    private suspend fun <T> exchangeOk(
        methodId: Int,
        body: ByteArray,
        decoder: (ByteArray) -> T,
    ): T = domainExchange(
        domainId = LinkConstants.WIFI_DOMAIN_ID,
        domainMajor = LinkConstants.WIFI_DOMAIN_MAJOR,
        methodId = methodId,
        body = body,
        requireWifi = true,
        decoder = decoder,
    )

    private suspend fun <T> coreExchangeOk(
        methodId: Int,
        body: ByteArray,
        decoder: (ByteArray) -> T,
    ): T = domainExchange(
        domainId = LinkConstants.CORE_DOMAIN_ID,
        domainMajor = LinkConstants.CORE_DOMAIN_MAJOR,
        methodId = methodId,
        body = body,
        requireWifi = false,
        decoder = decoder,
    )

    private suspend fun <T> domainExchange(
        domainId: Int,
        domainMajor: Int,
        methodId: Int,
        body: ByteArray,
        requireWifi: Boolean,
        decoder: (ByteArray) -> T,
    ): T = mutex.withLock {
        if (closed.get()) {
            throw LinkException.InvalidWire("wifi client is closed")
        }
        /* Establish the connection and fetch the manifest first: a fresh
         * client must learn the advertised methods before the gate can
         * apply. */
        val (activeSession, activeBootId) = ensureConnectedLocked()
        if (requireWifi && methodId !in wifiMethods) {
            throw LinkException.Protocol("wifi method $methodId is not published by the device manifest")
        }
        val callId = activeSession.nextRequestId()
        val payload = try {
            LinkWire.buildRequest(
                domainId = domainId,
                domainMajor = domainMajor,
                methodId = methodId,
                callId = callId,
                bootId = activeBootId,
                body = body,
            )
        } catch (error: LinkException) {
            throw LinkException.Protocol("wifi request encode failed", error)
        }
        val plaintext = try {
            activeSession.request(LinkChannel.CONTROL, payload)
        } catch (error: Throwable) {
            /* A failed exchange retires the session; the next call
             * reconnects with a fresh epoch and call ids. */
            clearConnectionLocked()
            throw error
        } finally {
            payload.fill(0)
        }
        val response = try {
            LinkWire.parseResponse(
                payload = plaintext,
                expectedDomainId = domainId,
                expectedMajor = domainMajor,
                expectedMethodId = methodId,
                expectedCallId = callId,
                expectedBootId = activeBootId,
                bodyStatuses = setOf(LinkError.OK),
                maxBodyBytes = LinkConstants.MAX_CONTROL_BODY_BYTES,
            )
        } catch (error: Throwable) {
            /* A malformed protected response means the epoch is unreliable. */
            clearConnectionLocked()
            throw error
        } finally {
            plaintext.fill(0)
        }
        if (response.status != LinkError.OK) {
            /* A replay CONFLICT marks the epoch unreliable (framing.md): the
             * device never dispatches it, and the cached session must be
             * retired so the next call reconnects with a fresh epoch. */
            if (response.status == LinkError.CONFLICT) {
                clearConnectionLocked()
            }
            /* Device-wide INTERNAL escape hatch (operations.md): the device
             * reports an unrecoverable handler/invariant failure. Retire the
             * cached session so the next call reconnects and re-checks the
             * public link state before touching the device again. */
            if (response.status == LinkError.INTERNAL) {
                clearConnectionLocked()
            }
            val allowed = allowedStatuses(domainId, methodId)
            if (response.status !in allowed && response.status !in GLOBAL_ROUTING_ERRORS &&
                response.status !in DEVICE_ESCAPE_HATCH_STATUSES
            ) {
                /* A status outside the method's allowed set is a protocol
                 * violation; retire the session. */
                clearConnectionLocked()
                throw LinkException.Protocol(
                    "unexpected status ${response.status} for method $methodId",
                )
            }
            /* Valid remote non-OK responses carry an empty body; surface the
             * remote condition without retiring the session. */
            throw WifiRemoteException(
                response.status,
                "wifi method $methodId failed with ${response.status}",
            )
        }
        try {
            decoder(response.body)
        } catch (error: Throwable) {
            /* A body that fails typed decoding is a local protocol failure. */
            clearConnectionLocked()
            throw error
        }
    }

    private fun allowedStatuses(domainId: Int, methodId: Int): Set<LinkError> = when {
        domainId == LinkConstants.CORE_DOMAIN_ID && methodId == LinkConstants.METHOD_GET_OPERATION ->
            CORE_GET_OPERATION_STATUSES
        domainId == LinkConstants.CORE_DOMAIN_ID && methodId == LinkConstants.METHOD_CANCEL_OPERATION ->
            CORE_CANCEL_OPERATION_STATUSES
        else -> WIFI_ALLOWED_STATUSES[methodId] ?: emptySet()
    }

    /** Fetches and strictly validates the runtime manifest over the fresh
     * Security 2 session; returns the exact advertised Wi-Fi method set
     * (empty when the domain is not published). */
    private suspend fun fetchManifestMethods(
        activeSession: LinkSession,
        activeBootId: Long,
    ): Set<Int> {
        val callId = activeSession.nextRequestId()
        val payload = LinkWire.buildRequest(
            domainId = LinkConstants.CORE_DOMAIN_ID,
            domainMajor = LinkConstants.CORE_DOMAIN_MAJOR,
            methodId = LinkConstants.METHOD_GET_MANIFEST,
            callId = callId,
            bootId = activeBootId,
            body = ByteArray(0),
        )
        val plaintext = try {
            activeSession.request(LinkChannel.SESSION, payload)
        } finally {
            payload.fill(0)
        }
        val response = try {
            LinkWire.parseResponse(
                payload = plaintext,
                expectedDomainId = LinkConstants.CORE_DOMAIN_ID,
                expectedMajor = LinkConstants.CORE_DOMAIN_MAJOR,
                expectedMethodId = LinkConstants.METHOD_GET_MANIFEST,
                expectedCallId = callId,
                expectedBootId = activeBootId,
                bodyStatuses = setOf(LinkError.OK),
                maxBodyBytes = LinkConstants.MAX_SESSION_BODY_BYTES,
            )
        } finally {
            plaintext.fill(0)
        }
        if (response.status != LinkError.OK) {
            throw LinkException.Protocol("get_manifest failed with ${response.status}")
        }
        val manifest = Manifest.decode(response.body)
        return validateWifiManifest(manifest)
    }

    /** Validates the manifest exactly like the repository does and returns
     * the advertised Wi-Fi methods. */
    private fun validateWifiManifest(manifest: Manifest): Set<Int> {
        val protocol = manifest.protocolVersion
        val profile = manifest.profileVersion
        val framing = manifest.framing
        val security = manifest.security
        if (protocol.major != LinkConstants.PROTOCOL_MAJOR ||
            profile.major != LinkConstants.PROFILE_MAJOR ||
            protocol.minor != LinkConstants.PROTOCOL_MINOR ||
            profile.minor != LinkConstants.PROFILE_MINOR ||
            framing.framingVersion != LinkConstants.FRAMING_VERSION ||
            framing.headerBytes != LinkConstants.FRAMING_HEADER_BYTES ||
            framing.preferredAttMtu != LinkConstants.PREFERRED_ATT_MTU ||
            framing.maximumSessionMessageBytes != LinkConstants.MAX_SESSION_MESSAGE_BYTES ||
            framing.maximumControlMessageBytes != LinkConstants.MAX_CONTROL_MESSAGE_BYTES ||
            framing.maximumDomainPayloadBytes != LinkConstants.MAX_DOMAIN_PAYLOAD_BYTES ||
            security.protocommSecurityVersion != LinkConstants.PROTOCOMM_SECURITY_VERSION ||
            security.protocommSecurityPatchVersion != LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION ||
            !security.leSecureConnectionsOnly ||
            security.encryptionKeyBytes != LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES ||
            security.maximumBonds != LinkConstants.MAXIMUM_BONDS ||
            !security.localConfirmationForGrants ||
            !security.qrBootstrapUsesPop ||
            !security.publicBootstrapUsesScLocalConfirmation
        ) {
            throw LinkException.Protocol("incompatible device manifest")
        }
        val wifi = manifest.domains.firstOrNull {
            it.domainId == LinkConstants.WIFI_DOMAIN_ID
        }
        if (wifi == null) {
            return emptySet()
        }
        if (wifi.major != LinkConstants.WIFI_DOMAIN_MAJOR || wifi.minor != 0) {
            throw LinkException.Protocol("wifi domain version is unsupported")
        }
        /* Validate every published method against its frozen descriptor and
         * reject unknown ids. A device that only implements a subset of the
         * registered Wi-Fi methods stays usable: the per-method gate below
         * surfaces a clean "method not published" for the missing ones. */
        for (actual in wifi.methods) {
            val descriptor = WIFI_METHOD_DESCRIPTORS[actual.methodId]
                ?: throw LinkException.Protocol(
                    "wifi domain publishes unknown method ${actual.methodId}",
                )
            if (actual.permissionId != descriptor.permissionId ||
                actual.asynchronous != descriptor.asynchronous ||
                actual.maximumRequestBytes != descriptor.maximumRequestBytes ||
                actual.maximumResponseBytes != descriptor.maximumResponseBytes
            ) {
                throw LinkException.Protocol(
                    "wifi method ${actual.methodId} descriptor mismatch",
                )
            }
        }
        return wifi.methods.map { it.methodId }.toSet()
    }

    /** Must run inside [mutex]. */
    private suspend fun ensureConnectedLocked(): Pair<LinkSession, Long> {
        val cached = cachedConnection()
        if (cached != null) return cached
        val journal = loadCommittedJournal()
        val newTransport = transportFactory()
        var newSession: LinkSession? = null
        try {
            val info = newTransport.connect()
            val publicState = newTransport.readPublicState()
            if (publicState.error) {
                throw LinkException.Protocol("device runtime is in an unrecoverable error state")
            }
            if (info.bootId != publicState.bootId) {
                throw LinkException.Protocol("device boot changed during connection setup")
            }
            /* Reconcile a stale journal boot id with the live device boot and
             * persist the adjustment so later resumes see the current boot. */
            val reconciled = if (journal.bootId != 0L && journal.bootId != publicState.bootId) {
                journal.onDeviceBootChanged(publicState.bootId, wallClock())
                    .also { journalStore.save(it) }
            } else {
                journal
            }
            newSession = LinkSession(newTransport)
            val password = vault.unwrap(reconciled.wrappedCredential)
            try {
                newSession.bootstrap(password)
            } finally {
                password.fill(0)
            }
            val postState = newTransport.readPublicState()
            if (postState.error || !postState.authorized) {
                throw LinkException.Protocol("device is not authorized after bootstrap")
            }
            if (postState.bootId != publicState.bootId) {
                throw LinkException.Protocol("device boot changed during bootstrap")
            }
            /* Derive the Wi-Fi method gate from the current manifest; a
             * failed fetch retires the connection so the next call retries. */
            val manifestMethods = fetchManifestMethods(newSession, publicState.bootId)
            synchronized(connectionLock) {
                if (closed.get()) {
                    throw LinkException.InvalidWire("wifi client is closed")
                }
                transport = newTransport
                session = newSession
                bootId = publicState.bootId
                wifiMethods = manifestMethods
            }
            return newSession to publicState.bootId
        } catch (error: Throwable) {
            /* Close the unpublished session and disconnect the transport so
             * no Security 2 state survives a failed setup. */
            newSession?.close()
            try {
                newTransport.disconnect()
            } catch (_: Throwable) {
                // best-effort teardown of an unpublished connection
            }
            throw error
        }
    }

    private fun cachedConnection(): Pair<LinkSession, Long>? = synchronized(connectionLock) {
        val activeTransport = transport
        val activeSession = session
        if (activeTransport != null && activeSession != null && bootId != 0L) {
            activeSession to bootId
        } else {
            null
        }
    }

    private fun clearConnectionLocked() {
        val (oldTransport, oldSession) = synchronized(connectionLock) {
            val t = transport
            val s = session
            transport = null
            session = null
            bootId = 0L
            wifiMethods = emptySet()
            t to s
        }
        oldSession?.close()
        oldTransport?.disconnect()
    }

    private suspend fun loadCommittedJournal(): BindingJournal {
        val journal = journalStore.load()
            ?: throw LinkException.InvalidWire("no binding journal")
        if (journal.state != BindingJournalState.COMMITTED) {
            throw LinkException.InvalidWire("binding is not committed")
        }
        return journal
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        /* Take the execution mutex so teardown cannot interleave with an
         * in-flight exchange; runBlocking bounds the wait on close(). */
        runBlocking { mutex.withLock { clearConnectionLocked() } }
    }

    internal companion object {
        /** Asynchronous Wi-Fi methods that return `OperationAccepted`. */
        val WIFI_ASYNC_METHODS = setOf(2, 4, 5, 6, 7, 8)

        /** Frozen Wi-Fi v1 method descriptors (schemas/domains/wifi/v1.yaml). */
        val WIFI_METHOD_DESCRIPTORS = mapOf(
            1 to com.microtech.link.tlv.MethodDescriptor(1, LinkConstants.PERMISSION_WIFI_READ, false, 0, 256),
            2 to com.microtech.link.tlv.MethodDescriptor(2, LinkConstants.PERMISSION_WIFI_SCAN, true, 8, 16),
            3 to com.microtech.link.tlv.MethodDescriptor(3, LinkConstants.PERMISSION_WIFI_READ, false, 32, 768),
            4 to com.microtech.link.tlv.MethodDescriptor(4, LinkConstants.PERMISSION_WIFI_WRITE, true, 160, 16),
            5 to com.microtech.link.tlv.MethodDescriptor(5, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
            6 to com.microtech.link.tlv.MethodDescriptor(6, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
            7 to com.microtech.link.tlv.MethodDescriptor(7, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
            8 to com.microtech.link.tlv.MethodDescriptor(8, LinkConstants.PERMISSION_WIFI_WRITE, true, 8, 16),
        )

        /** Global routing errors may accompany any method with an empty body. */
        val GLOBAL_ROUTING_ERRORS = setOf(
            LinkError.MALFORMED_FRAME,
            LinkError.UNSUPPORTED_VERSION,
            LinkError.UNSUPPORTED_OPERATION,
            LinkError.UNSUPPORTED_CAPABILITY,
            LinkError.UNAUTHENTICATED,
            LinkError.PERMISSION_DENIED,
            LinkError.CONFLICT,
        )

        /** Device-wide escape hatch (operations.md): an empty-body INTERNAL
         * may accompany any method, independent of its `allowed_statuses`
         * list. The connection is retired on receipt (see `call`). */
        val DEVICE_ESCAPE_HATCH_STATUSES = setOf(LinkError.INTERNAL)

        /** Method-specific `allowed_statuses` (schemas/domains/wifi/v1.yaml). */
        val WIFI_ALLOWED_STATUSES = mapOf(
            1 to setOf(LinkError.UNAVAILABLE, LinkError.STORAGE, LinkError.INTERNAL),
            2 to setOf(LinkError.RESOURCE_EXHAUSTED, LinkError.BUSY, LinkError.UNAVAILABLE, LinkError.INTERNAL),
            3 to setOf(LinkError.NOT_FOUND, LinkError.UNAVAILABLE, LinkError.INTERNAL),
            4 to setOf(
                LinkError.INVALID_ARGUMENT, LinkError.CONFLICT, LinkError.RESOURCE_EXHAUSTED,
                LinkError.STORAGE, LinkError.INTERNAL, LinkError.UNAVAILABLE,
            ),
            5 to setOf(LinkError.BUSY, LinkError.UNAVAILABLE, LinkError.INTERNAL),
            6 to setOf(LinkError.NOT_FOUND, LinkError.BUSY, LinkError.UNAVAILABLE, LinkError.INTERNAL),
            7 to setOf(LinkError.NOT_FOUND, LinkError.STORAGE, LinkError.INTERNAL, LinkError.UNAVAILABLE),
            8 to setOf(LinkError.INVALID_ARGUMENT, LinkError.UNAVAILABLE, LinkError.INTERNAL),
        )

        val CORE_GET_OPERATION_STATUSES = setOf(LinkError.NOT_FOUND, LinkError.UNAVAILABLE)
        val CORE_CANCEL_OPERATION_STATUSES = setOf(LinkError.NOT_FOUND, LinkError.BUSY, LinkError.UNAVAILABLE)
    }
}
