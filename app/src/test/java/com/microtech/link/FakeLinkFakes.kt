package com.microtech.link

import com.microtech.link.storage.BindingJournalStore
import com.microtech.link.storage.CredentialVault
import com.microtech.link.tlv.AuthorizationResult
import com.microtech.link.tlv.AuthorizationState
import com.microtech.link.tlv.AuthorizeCommitRequest
import com.microtech.link.tlv.AuthorizePrepareRequest
import com.microtech.link.tlv.AuthorizePrepareResponse
import com.microtech.link.tlv.DomainDescriptor
import com.microtech.link.tlv.FramingLimits
import com.microtech.link.tlv.GetAuthorizationRequest
import com.microtech.link.tlv.LinkError
import com.microtech.link.tlv.Manifest
import com.microtech.link.tlv.MethodDescriptor
import com.microtech.link.tlv.ProtocolVersion
import com.microtech.link.tlv.SecurityRequirements
import com.microtech.link.tlv.Snapshot
import com.microtech.link.wire.ApplicationHeader
import com.microtech.link.wire.LinkState
import com.microtech.link.wire.LinkWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

data class ObservedLinkRequest(
    val channel: LinkChannel,
    val methodId: Int,
    val callId: Long,
    val recovery: Boolean,
)

class FakeLinkDeviceProtocol(
    var confirmationsRequired: Int = 0,
    var failCommitOnce: Throwable? = null,
    var recoveryAvailable: Boolean = true,
    var recoveryCredentialMatches: Boolean = true,
    var recoveryError: LinkError? = null,
    var recoveryMalformedSuccess: Boolean = false,
    var recoveryInvalidAuthorizationId: Boolean = false,
    /** First N `GetAuthorization` probes answer `OK` with a
     * `CONFIRMATION_PENDING` result before falling through to the normal
     * recovery response. */
    var recoveryPendingResponses: Int = 0,
    var malformedResponseOnce: Boolean = false,
    var commitCredentialMatches: Boolean = true,
    var commitMalformedSuccess: Boolean = false,
    var commitError: LinkError? = null,
    var commitErrorValue: Int? = null,
    /** When set, `AuthorizePrepare` answers this non-OK status with an empty
     * body (e.g. RESOURCE_EXHAUSTED for an occupied administrator slot). */
    var prepareError: LinkError? = null,
    /** When set, `GetManifest` answers this non-OK status with an empty body. */
    var manifestError: LinkError? = null,
    /** When set, `GetLinkSnapshot` answers this non-OK status with an empty body. */
    var snapshotError: LinkError? = null,
    var snapshotEventSequence: Long = 1,
    var manifest: Manifest = defaultManifest(),
) {
    val txnId = 0x1122334455667788L
    val credentialId: ByteArray = (1..16).map { it.toByte() }.toByteArray()
    val applicationPassword: ByteArray = (0x20..0x2f).map { it.toByte() }.toByteArray()
    val deviceAuthId: ByteArray = (0x40..0x4f).map { it.toByte() }.toByteArray()
    val confirmationToken = 0x0102030405060708L
    var committed = false
    var commitRequestCount = 0
    var onCommitRequest: (() -> Unit)? = null
    var onCommitSuccess: (() -> Unit)? = null
    var onSnapshotRequest: (() -> Unit)? = null
    val observedRequests = mutableListOf<ObservedLinkRequest>()

    fun handle(channel: LinkChannel, plaintext: ByteArray): ByteArray {
        val header = ApplicationHeader.parse(
            plaintext.copyOfRange(0, ApplicationHeader.BYTES),
            ApplicationHeader.KIND_REQUEST,
        )
        observedRequests += ObservedLinkRequest(
            channel = channel,
            methodId = header.methodId,
            callId = header.callId,
            recovery = header.recovery,
        )
        if (malformedResponseOnce) {
            malformedResponseOnce = false
            return byteArrayOf(0x80.toByte())
        }
        val body = plaintext.copyOfRange(ApplicationHeader.BYTES, plaintext.size)
        val response = when (header.methodId) {
            LinkConstants.METHOD_GET_MANIFEST -> manifestResponse(header)
            LinkConstants.METHOD_GET_LINK_SNAPSHOT -> snapshotResponse(header)
            LinkConstants.METHOD_AUTHORIZE_PREPARE -> prepareResponse(header, body)
            LinkConstants.METHOD_AUTHORIZE_COMMIT -> commitResponse(header, body)
            LinkConstants.METHOD_GET_AUTHORIZATION -> recoveryResponse(header, body)
            else -> LinkWire.buildRequest(
                domainId = LinkConstants.CORE_DOMAIN_ID,
                domainMajor = LinkConstants.CORE_DOMAIN_MAJOR,
                methodId = header.methodId,
                callId = header.callId,
                bootId = header.bootId,
                body = EMPTY_BODY,
            ).let { request ->
                respond(
                    header = header,
                    status = LinkError.UNSUPPORTED_OPERATION,
                    body = ByteArray(0),
                )
            }
        }
        return response
    }

    private fun respond(header: ApplicationHeader.Header, status: LinkError, body: ByteArray): ByteArray {
        val responseHeader = ApplicationHeader.encodeResponse(
            domainId = header.domainId,
            domainMajor = header.domainMajor,
            methodId = header.methodId,
            callId = header.callId,
            bootId = header.bootId,
        )
        val statusBytes = byteArrayOf((status.value and 0xff).toByte(), 0)
        return responseHeader + statusBytes + body
    }

    private fun manifestResponse(header: ApplicationHeader.Header): ByteArray {
        manifestError?.let { return respond(header, it, ByteArray(0)) }
        val body = Manifest.encode(manifest)
        return respond(header, LinkError.OK, body)
    }

    private fun snapshotResponse(header: ApplicationHeader.Header): ByteArray {
        snapshotError?.let { return respond(header, it, ByteArray(0)) }
        onSnapshotRequest?.invoke()
        val linkState = LinkState.parse(linkStateBytes(header.bootId)).encode()
        val body = Snapshot.encode(
            Snapshot(
                eventSequence = snapshotEventSequence,
                linkState = linkState,
                operations = emptyList(),
            ),
        )
        return respond(header, LinkError.OK, body)
    }

    private fun linkStateBytes(bootId: Long): ByteArray {
        val flags = LinkState.FLAG_BOUND or
            LinkState.FLAG_AUTHENTICATED or
            LinkState.FLAG_AUTHORIZED
        return byteArrayOf(2, 0, 2, 0) +
            byteArrayOf(
                (flags and 0xff).toByte(),
                ((flags ushr 8) and 0xff).toByte(),
                ((flags ushr 16) and 0xff).toByte(),
                ((flags ushr 24) and 0xff).toByte(),
            ) +
            longLe(bootId)
    }

    private fun longLe(value: Long): ByteArray {
        val bytes = ByteArray(8)
        for (i in 0 until 8) {
            bytes[i] = ((value ushr (8 * i)) and 0xff).toByte()
        }
        return bytes
    }

    private fun prepareResponse(header: ApplicationHeader.Header, body: ByteArray): ByteArray {
        prepareError?.let { return respond(header, it, ByteArray(0)) }
        val request = AuthorizePrepareRequest.decode(body)
        val response = AuthorizePrepareResponse(
            authorizationTxnId = txnId,
            credentialId = credentialId.copyOf(),
            applicationPassword = applicationPassword.copyOf(),
            expiresInMs = 60_000,
            requestedPermissions = request.requestedPermissions,
        )
        return respond(header, LinkError.OK, AuthorizePrepareResponse.encode(response))
    }

    private fun commitResponse(header: ApplicationHeader.Header, body: ByteArray): ByteArray {
        commitRequestCount++
        onCommitRequest?.invoke()
        val commit = AuthorizeCommitRequest.decode(body)
        val valid = commit.authorizationTxnId == txnId &&
            commit.credentialId.contentEquals(credentialId)
        if (!valid) {
            return respond(header, LinkError.INVALID_ARGUMENT, ByteArray(0))
        }
        if (confirmationsRequired > 0) {
            confirmationsRequired--
            return respond(
                header,
                LinkError.CONFIRMATION_REQUIRED,
                AuthorizationResult.encode(
                    AuthorizationResult(
                        credentialId = credentialId.copyOf(),
                        deviceAuthorizationId = deviceAuthId.copyOf(),
                        state = AuthorizationState.CONFIRMATION_PENDING,
                        grantedPermissions = REQUESTED_PERMISSIONS,
                        confirmationToken = confirmationToken,
                    ),
                ),
            )
        }
        commitErrorValue?.let { errorValue ->
            return respond(header, LinkError.fromValue(errorValue.toLong()), ByteArray(0))
        }
        commitError?.let { error ->
            return respond(header, error, ByteArray(0))
        }
        committed = true
        onCommitSuccess?.invoke()
        failCommitOnce?.let {
            failCommitOnce = null
            throw it
        }
        if (commitMalformedSuccess) {
            return respond(header, LinkError.OK, ByteArray(0))
        }
        return respond(
            header,
            LinkError.OK,
            AuthorizationResult.encode(
                AuthorizationResult(
                    credentialId = if (commitCredentialMatches) credentialId.copyOf() else ByteArray(16) { 9 },
                    deviceAuthorizationId = deviceAuthId.copyOf(),
                    state = AuthorizationState.AUTHORIZED,
                    grantedPermissions = REQUESTED_PERMISSIONS,
                    confirmationToken = null,
                ),
            ),
        )
    }

    private fun recoveryResponse(header: ApplicationHeader.Header, body: ByteArray): ByteArray {
        if (!header.recovery) {
            return respond(header, LinkError.INVALID_ARGUMENT, ByteArray(0))
        }
        if (recoveryPendingResponses > 0) {
            recoveryPendingResponses--
            return respond(
                header,
                LinkError.OK,
                AuthorizationResult.encode(
                    AuthorizationResult(
                        credentialId = credentialId.copyOf(),
                        deviceAuthorizationId = deviceAuthId.copyOf(),
                        state = AuthorizationState.CONFIRMATION_PENDING,
                        grantedPermissions = REQUESTED_PERMISSIONS,
                        confirmationToken = confirmationToken,
                    ),
                ),
            )
        }
        recoveryError?.let {
            return respond(header, it, ByteArray(0))
        }
        if (recoveryMalformedSuccess) {
            return respond(header, LinkError.OK, ByteArray(0))
        }
        val credential = GetAuthorizationRequest.decode(body).credentialId
        if (!recoveryAvailable || !committed || !credential.contentEquals(credentialId)) {
            return respond(header, LinkError.NOT_FOUND, ByteArray(0))
        }
        return respond(
            header,
            LinkError.OK,
            if (recoveryInvalidAuthorizationId) {
                /* Raw TLV bypassing the strict encoder: an all-zero
                 * device_authorization_id must be rejected by the App decoder. */
                com.microtech.link.tlv.TlvBuilder(256)
                    .bytes(1, credentialId)
                    .bytes(2, ByteArray(16))
                    .enum(3, AuthorizationState.AUTHORIZED.value)
                    .uint(4, 1)
                    .build()
            } else {
                AuthorizationResult.encode(
                    AuthorizationResult(
                        credentialId = if (recoveryCredentialMatches) credentialId.copyOf() else ByteArray(16) { 5 },
                        deviceAuthorizationId = deviceAuthId.copyOf(),
                        state = AuthorizationState.AUTHORIZED,
                        grantedPermissions = REQUESTED_PERMISSIONS,
                        confirmationToken = null,
                    ),
                )
            },
        )
    }

    companion object {
        val REQUESTED_PERMISSIONS = listOf(
            LinkConstants.PERMISSION_CORE_READ,
            LinkConstants.PERMISSION_CORE_BIND,
            LinkConstants.PERMISSION_CORE_OPERATE,
            LinkConstants.PERMISSION_WIFI_READ,
            LinkConstants.PERMISSION_WIFI_SCAN,
            LinkConstants.PERMISSION_WIFI_WRITE,
        )

        val EMPTY_BODY = ByteArray(0)

        fun defaultManifest(): Manifest = Manifest(
            protocolVersion = ProtocolVersion(2, 0),
            profileVersion = ProtocolVersion(2, 0),
            framing = FramingLimits(
                framingVersion = 1,
                headerBytes = 8,
                preferredAttMtu = 498,
                maximumControlMessageBytes = 4096,
                maximumSessionMessageBytes = 1024,
                maximumDomainPayloadBytes = 3072,
            ),
            security = SecurityRequirements(
                leSecureConnectionsOnly = true,
                encryptionKeyBytes = LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES,
                maximumBonds = 1,
                protocommSecurityVersion = 2,
                protocommSecurityPatchVersion = 1,
                localConfirmationForGrants = true,
                qrBootstrapUsesPop = true,
                publicBootstrapUsesScLocalConfirmation = true,
            ),
            domains = listOf(
                DomainDescriptor(
                    domainId = 0,
                    major = 2,
                    minor = 0,
                    methods = listOf(
                        MethodDescriptor(1, 1, false, 0, 1005),
                        MethodDescriptor(2, 1, false, 0, 1005),
                        MethodDescriptor(3, 2, false, 80, 256),
                        MethodDescriptor(4, 2, false, 64, 256),
                        MethodDescriptor(5, 1, false, 20, 256),
                        MethodDescriptor(6, 1, false, 32, 3072),
                        MethodDescriptor(7, 3, false, 32, 3072),
                    ),
                ),
            ),
        )
    }
}

class FakeLinkTransport(
    private val device: FakeDeviceLinkDevice,
    var bootId: Long = 42,
    var bindable: Boolean = true,
    var publicDiscovery: Boolean = false,
    var authorized: Boolean = true,
    var publicInstanceId: Int? = null,
) : LinkTransport {
    private val mutableEvents =
        kotlinx.coroutines.flow.MutableSharedFlow<LinkTransportEvent>(extraBufferCapacity = 8)
    override val events = mutableEvents
    var failNextExchange: Throwable? = null
    var mutateNextResponse: ((ByteArray) -> ByteArray)? = null
    var connectCount = 0
    var disconnectCount = 0
    var connectFailure: Throwable? = null
    var connectAfterRejectFailure: Throwable? = null
    var connectGate: CompletableDeferred<Unit>? = null
    var exchangeResponseGate: CompletableDeferred<Unit>? = null
    var publicProtocolMajor = 2
    var publicProfileMajor = 2
    var publicStateReadCount = 0
    var failPublicStateReadAtCall: Int? = null
    var publicStateReadFailure: Throwable? = null
    var ignoreConnectCancellation = false
    /** Set by [rejectCurrentCandidate]; tests may reset it to simulate a
     * fresh candidate scan (e.g. for expiry-retry recovery tests). */
    var candidateRejected = false

    override suspend fun connect(): LinkTransportInfo {
        connectCount++
        connectFailure?.let { throw it }
        if (candidateRejected) {
            connectAfterRejectFailure?.let { throw it }
            throw LinkException.NoRecoveryCandidate("no recovery candidates")
        }
        connectGate?.let { gate ->
            if (ignoreConnectCancellation) {
                withContext(NonCancellable) { gate.await() }
            } else {
                gate.await()
            }
        }
        return LinkTransportInfo(bootId, 498, publicInstanceId)
    }

    override suspend fun readPublicState(): LinkState {
        publicStateReadCount++
        if (publicStateReadCount == failPublicStateReadAtCall) {
            throw requireNotNull(publicStateReadFailure)
        }
        val flags = if (bindable) {
            LinkState.FLAG_BINDABLE
        } else if (publicDiscovery) {
            LinkState.FLAG_PUBLIC_DISCOVERY
        } else {
            0
        }
        val sessionFlags = if (bindable || publicDiscovery) {
            0
        } else if (authorized) {
            LinkState.FLAG_BOUND or LinkState.FLAG_AUTHENTICATED or LinkState.FLAG_AUTHORIZED
        } else {
            LinkState.FLAG_BOUND or LinkState.FLAG_AUTHENTICATED
        }
        return LinkState.parse(
            byteArrayOf(
                publicProtocolMajor.toByte(),
                0,
                publicProfileMajor.toByte(),
                0,
            ) +
                byteArrayOf(
                    ((flags or sessionFlags) and 0xff).toByte(),
                    (((flags or sessionFlags) ushr 8) and 0xff).toByte(),
                    0,
                    0,
                ) +
                longLe(bootId),
        )
    }

    var subscribeLinkStateCalls = 0
    var subscribeLinkStateFailure: Throwable? = null

    override suspend fun subscribeLinkState() {
        subscribeLinkStateCalls++
        subscribeLinkStateFailure?.let { throw it }
    }

    private fun longLe(value: Long): ByteArray {
        val bytes = ByteArray(8)
        for (i in 0 until 8) {
            bytes[i] = ((value ushr (8 * i)) and 0xff).toByte()
        }
        return bytes
    }

    override suspend fun exchange(channel: LinkChannel, wire: ByteArray): ByteArray {
        failNextExchange?.let {
            failNextExchange = null
            throw it
        }
        val response = device.exchange(channel, wire)
        val responseGate = exchangeResponseGate
        exchangeResponseGate = null
        responseGate?.await()
        val mutation = mutateNextResponse
        mutateNextResponse = null
        return mutation?.invoke(response) ?: response
    }

    override fun disconnect() {
        disconnectCount++
    }

    override fun rejectCurrentCandidate() {
        candidateRejected = true
        disconnect()
    }

    fun emitDisconnected() {
        mutableEvents.tryEmit(LinkTransportEvent.Disconnected)
    }
}

class FakeCredentialVault : CredentialVault {
    var wrapFailure: Throwable? = null
    var unwrapPassword: ByteArray? = null
    var unwrapFailure: Throwable? = null

    override fun wrap(plaintext: ByteArray): ByteArray {
        wrapFailure?.let { throw it }
        return plaintext.copyOf()
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        unwrapFailure?.let { throw it }
        return (unwrapPassword ?: wrapped).copyOf()
    }
}

class FakeJournalStore : BindingJournalStore {
    private var journal: com.microtech.link.storage.BindingJournal? = null
    var loadFailure: Throwable? = null
    var saveFailure: Throwable? = null
    var saveReturnFailure: Throwable? = null
    var clearFailure: Throwable? = null
    var clearReturnFailure: Throwable? = null
    var loadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var saveReturnGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun load(): com.microtech.link.storage.BindingJournal? {
        loadGate?.await()
        loadFailure?.let { throw it }
        return journal?.copyOf()
    }

    override suspend fun save(journal: com.microtech.link.storage.BindingJournal) {
        saveFailure?.let { throw it }
        this.journal = journal.copyOf()
        val returnGate = saveReturnGate
        saveReturnGate = null
        returnGate?.await()
        val returnFailure = saveReturnFailure
        saveReturnFailure = null
        returnFailure?.let { throw it }
    }

    override suspend fun clear() {
        clearFailure?.let { throw it }
        journal = null
        val returnFailure = clearReturnFailure
        clearReturnFailure = null
        returnFailure?.let { throw it }
    }
}
