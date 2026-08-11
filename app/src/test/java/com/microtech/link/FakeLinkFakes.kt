package com.microtech.link

import com.google.protobuf.ByteString
import com.microtech.link.contract.v1.AuthorizationResult
import com.microtech.link.contract.v1.AuthorizationState
import com.microtech.link.contract.v1.BindingState
import com.microtech.link.contract.v1.Capabilities
import com.microtech.link.contract.v1.Envelope
import com.microtech.link.contract.v1.EnvelopeFlag
import com.microtech.link.contract.v1.FramingLimits
import com.microtech.link.contract.v1.LinkError
import com.microtech.link.contract.v1.LinkState
import com.microtech.link.contract.v1.ProfileVersion
import com.microtech.link.contract.v1.ProtocolVersion
import com.microtech.link.contract.v1.Request
import com.microtech.link.contract.v1.Response
import com.microtech.link.contract.v1.SecurityRequirements
import com.microtech.link.contract.v1.Snapshot
import com.microtech.link.storage.BindingJournalStore
import com.microtech.link.storage.CredentialVault
import com.microtech.link.wire.LinkWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

data class ObservedLinkRequest(
    val channel: LinkChannel,
    val requestId: Long,
    val bodyCase: Request.BodyCase,
    val flagsValues: List<Int>,
)

class FakeLinkDeviceProtocol(
    var confirmationsRequired: Int = 0,
    var failCommitOnce: Throwable? = null,
    var recoveryAvailable: Boolean = true,
    var recoveryCredentialMatches: Boolean = true,
    var recoveryError: LinkError? = null,
    var recoveryMalformedSuccess: Boolean = false,
    var recoveryInvalidAuthorizationId: Boolean = false,
    var malformedEnvelopeResponseOnce: Boolean = false,
    var commitCredentialMatches: Boolean = true,
    var commitMalformedSuccess: Boolean = false,
    var commitError: LinkError? = null,
    var commitErrorValue: Int? = null,
    var snapshotEventSequence: Long = 1,
) {
    val txnId = 0x1122334455667788L
    val credentialId: ByteArray = (1..16).map { it.toByte() }.toByteArray()
    val applicationPassword: ByteArray = (0x20..0x2f).map { it.toByte() }.toByteArray()
    val deviceAuthId: ByteArray = (0x40..0x4f).map { it.toByte() }.toByteArray()
    var committed = false
    var commitRequestCount = 0
    var onCommitRequest: (() -> Unit)? = null
    var onCommitSuccess: (() -> Unit)? = null
    var onSnapshotRequest: (() -> Unit)? = null
    val observedRequests = mutableListOf<ObservedLinkRequest>()

    fun handle(channel: LinkChannel, plaintext: ByteArray): ByteArray {
        val envelope = Envelope.parseFrom(plaintext)
        LinkWire.validateEnvelope(envelope)
        observedRequests += ObservedLinkRequest(
            channel = channel,
            requestId = envelope.request.requestId,
            bodyCase = envelope.request.bodyCase,
            flagsValues = envelope.flagsValueList.toList(),
        )
        if (malformedEnvelopeResponseOnce) {
            malformedEnvelopeResponseOnce = false
            return byteArrayOf(0x80.toByte())
        }
        val request = envelope.request
        val response = when (request.bodyCase) {
            Request.BodyCase.GET_CAPABILITIES -> Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(LinkError.LINK_ERROR_OK)
                .setCapabilities(capabilities())
                .build()
            Request.BodyCase.GET_LINK_SNAPSHOT -> {
                onSnapshotRequest?.invoke()
                Response.newBuilder()
                    .setRequestId(request.requestId)
                    .setError(LinkError.LINK_ERROR_OK)
                    .setSnapshot(snapshot(envelope.bootId))
                    .build()
            }
            Request.BodyCase.AUTHORIZE_PREPARE -> prepare(request)
            Request.BodyCase.AUTHORIZE_COMMIT -> commit(request)
            Request.BodyCase.GET_AUTHORIZATION -> recovery(envelope, request)
            else -> Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(LinkError.LINK_ERROR_UNSUPPORTED_OPERATION)
                .build()
        }
        return Envelope.newBuilder()
            .setProtocolMajor(LinkConstants.PROTOCOL_MAJOR)
            .setBootId(envelope.bootId)
            .setResponse(response)
            .build()
            .toByteArray()
    }

    private fun prepare(request: Request): Response = Response.newBuilder()
        .setRequestId(request.requestId)
        .setError(LinkError.LINK_ERROR_OK)
        .setAuthorizationPrepare(
            com.microtech.link.contract.v1.AuthorizePrepareResponse.newBuilder()
                .setAuthorizationTxnId(txnId)
                .setCredentialId(ByteString.copyFrom(credentialId))
                .setApplicationPassword(ByteString.copyFrom(applicationPassword))
                .setExpiresInMs(60_000),
        )
        .build()

    private fun commit(request: Request): Response {
        commitRequestCount++
        onCommitRequest?.invoke()
        val commit = request.authorizeCommit
        val valid = commit.authorizationTxnId == txnId &&
            commit.credentialId.toByteArray().contentEquals(credentialId)
        if (!valid) {
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(LinkError.LINK_ERROR_INVALID_ARGUMENT)
                .build()
        }
        if (confirmationsRequired > 0) {
            confirmationsRequired--
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(LinkError.LINK_ERROR_CONFIRMATION_REQUIRED)
                .build()
        }
        commitErrorValue?.let { errorValue ->
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setErrorValue(errorValue)
                .build()
        }
        commitError?.let { error ->
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(error)
                .build()
        }
        committed = true
        onCommitSuccess?.invoke()
        failCommitOnce?.let {
            failCommitOnce = null
            throw it
        }
        val response = Response.newBuilder()
            .setRequestId(request.requestId)
            .setError(LinkError.LINK_ERROR_OK)
        if (commitMalformedSuccess) return response.build()
        return response
            .setAuthorizationResult(
                AuthorizationResult.newBuilder()
                    .setCredentialId(
                        ByteString.copyFrom(
                            if (commitCredentialMatches) credentialId else ByteArray(16) { 9 },
                        ),
                    )
                    .setDeviceAuthorizationId(ByteString.copyFrom(deviceAuthId))
                    .setState(AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED),
            )
            .build()
    }

    private fun recovery(envelope: Envelope, request: Request): Response {
        if (!envelope.flagsList.contains(EnvelopeFlag.ENVELOPE_FLAG_RECOVERY_QUERY)) {
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(LinkError.LINK_ERROR_INVALID_ARGUMENT)
                .build()
        }
        recoveryError?.let {
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(it)
                .build()
        }
        if (recoveryMalformedSuccess) {
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(LinkError.LINK_ERROR_OK)
                .build()
        }
        val credential = request.getAuthorization.credentialId.toByteArray()
        if (!recoveryAvailable || !committed || !credential.contentEquals(credentialId)) {
            return Response.newBuilder()
                .setRequestId(request.requestId)
                .setError(LinkError.LINK_ERROR_NOT_FOUND)
                .build()
        }
        return Response.newBuilder()
            .setRequestId(request.requestId)
            .setError(LinkError.LINK_ERROR_OK)
            .setAuthorizationResult(
                AuthorizationResult.newBuilder()
                    .setCredentialId(
                        ByteString.copyFrom(if (recoveryCredentialMatches) credentialId else ByteArray(16) { 5 }),
                    )
                    .setDeviceAuthorizationId(
                        ByteString.copyFrom(if (recoveryInvalidAuthorizationId) ByteArray(0) else deviceAuthId),
                    )
                    .setState(AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED),
            )
            .build()
    }

    private fun snapshot(bootId: Long): Snapshot = Snapshot.newBuilder()
        .setEventSequence(snapshotEventSequence)
        .setLinkState(
            LinkState.newBuilder()
                .setBootId(bootId)
                .setBindingState(BindingState.BINDING_STATE_BOUND)
                .setAuthorizationState(AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED)
                .setEncrypted(true)
                .setSecureConnectionsBondVerified(true)
                .setIdentityKnown(true),
        )
        .build()

    private fun capabilities(): Capabilities = Capabilities.newBuilder()
        .setProtocolVersion(ProtocolVersion.newBuilder().setMajor(1))
        .setProfileVersion(ProfileVersion.newBuilder().setMajor(1))
        .setFraming(
            FramingLimits.newBuilder()
                .setFramingVersion(1)
                .setHeaderBytes(8)
                .setPreferredAttMtu(498)
                .setMaximumControlMessageBytes(4096)
                .setMaximumSessionMessageBytes(1024),
        )
        .setSecurity(
            SecurityRequirements.newBuilder()
                .setLeSecureConnectionsOnly(true)
                .setEncryptionKeyBytes(16)
                .setMaximumBonds(1)
                .setProtocommSecurityVersion(2)
                .setProtocommSecurityPatchVersion(1)
                .setLocalConfirmationRequired(true)
                .setApplicationCredentialRequired(true),
        )
        .build()
}

class FakeLinkTransport(
    private val device: FakeDeviceLinkDevice,
    var bootId: Long = 42,
    var bindable: Boolean = true,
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
    var publicProtocolMajor = 1
    var publicProfileMajor = 1
    var publicStateReadCount = 0
    var failPublicStateReadAtCall: Int? = null
    var publicStateReadFailure: Throwable? = null
    var ignoreConnectCancellation = false
    private var candidateRejected = false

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
        return LinkTransportInfo(bootId, 498)
    }

    override suspend fun readPublicState(): com.microtech.link.contract.v1.PublicLinkState {
        publicStateReadCount++
        if (publicStateReadCount == failPublicStateReadAtCall) {
            throw requireNotNull(publicStateReadFailure)
        }
        return com.microtech.link.contract.v1.PublicLinkState.newBuilder()
            .setProtocolMajor(publicProtocolMajor)
            .setProfileMajor(publicProfileMajor)
            .setBootId(bootId)
            .setStateFlags(if (bindable) 1 else 0)
            .build()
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
