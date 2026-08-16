package com.microtech.link.wifi

import com.microtech.link.FakeCredentialVault
import com.microtech.link.FakeDeviceLinkDevice
import com.microtech.link.FakeJournalStore
import com.microtech.link.FakeLinkTransport
import com.microtech.link.LinkChannel
import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.storage.BindingJournal
import com.microtech.link.tlv.LinkError
import com.microtech.link.tlv.Manifest
import com.microtech.link.tlv.OperationAccepted
import com.microtech.link.tlv.OperationRequest
import com.microtech.link.tlv.OperationState
import com.microtech.link.tlv.OperationStatus
import com.microtech.link.tlv.ScanResults
import com.microtech.link.tlv.SetCredentialsRequest
import com.microtech.link.tlv.StartScanRequest
import com.microtech.link.tlv.WifiFailure
import com.microtech.link.tlv.WifiNetwork
import com.microtech.link.tlv.WifiSecurity
import com.microtech.link.tlv.WifiState
import com.microtech.link.tlv.WifiStatus
import com.microtech.link.wire.ApplicationHeader
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiClientTest {
    @Test
    fun readsStatusOverTheControlChannel() = runTest {
        val fixture = wifiFixture(this)
        val status = fixture.client.status()
        assertEquals(WifiState.CONNECTED, status.state)
        assertEquals(WifiFailure.NONE, status.failure)
        assertTrue(status.hasIpv4)
        fixture.client.close()
    }

    @Test
    fun scanFlowReturnsPagedNetworks() = runTest {
        val fixture = wifiFixture(this)
        val accepted = fixture.client.startScan(forceRefresh = true)
        assertEquals(1L, accepted.operationId)
        val results = fixture.client.scanResults(generation = 1, page = 0)
        assertEquals(1, results.networks.size)
        assertEquals("MT", String(results.networks.single().ssid, Charsets.UTF_8))
        assertEquals(WifiSecurity.PERSONAL, results.networks.single().security)
        assertEquals(false, results.hasMore)
        fixture.client.close()
    }

    @Test
    fun setCredentialsPollsUntilTerminalAndReturnsTheResultStatus() = runTest {
        val fixture = wifiFixture(this)
        val accepted = fixture.client.setCredentials(
            ssid = "MT".toByteArray(),
            password = "secret".toByteArray(),
            security = WifiSecurity.PERSONAL,
            clientSyncId = 1,
            autoConnect = true,
        )
        assertEquals(2L, accepted.operationId)

        val result = fixture.client.awaitWifiResult(accepted.operationId)
        assertEquals(WifiState.CONNECTED, result?.state)
        fixture.client.close()
    }

    @Test
    fun scanResultOperationsCarryNoPayload() = runTest {
        val fixture = wifiFixture(this)
        val accepted = fixture.client.startScan()
        val terminal = fixture.client.operation(accepted.operationId)
        assertEquals(OperationState.SUCCEEDED, terminal.state)
        assertNull(terminal.resultPayload)
        fixture.client.close()
    }

    @Test
    fun cancelOperationReturnsTheStableTerminalRecord() = runTest {
        val fixture = wifiFixture(this)
        val status = fixture.client.cancelOperation(9)
        assertEquals(OperationState.CANCELED, status.state)
        assertEquals(LinkError.OK, status.error)
        fixture.client.close()
    }

    @Test
    fun methodNotPublishedByTheManifestIsRejected() = runTest {
        val fixture = wifiFixture(this)
        FakeWifiDevice.publishedWifiMethods = setOf(1, 2, 3)
        try {
            val error = runCatching {
                fixture.client.setCredentials(
                    ssid = "MT".toByteArray(),
                    password = "secret".toByteArray(),
                    security = WifiSecurity.PERSONAL,
                    clientSyncId = 1,
                    autoConnect = true,
                )
            }.exceptionOrNull()
            assertTrue(error is LinkException.Protocol)
        } finally {
            FakeWifiDevice.reset()
        }
        fixture.client.close()
    }

    @Test
    fun validRemoteNonOkStatusSurfacesAsWifiRemoteException() = runTest {
        val fixture = wifiFixture(this)
        FakeWifiDevice.startScanStatus = LinkError.RESOURCE_EXHAUSTED
        try {
            val error = runCatching { fixture.client.startScan() }.exceptionOrNull()
            assertTrue(error is WifiRemoteException)
            assertEquals(LinkError.RESOURCE_EXHAUSTED, (error as WifiRemoteException).status)
            /* The session must survive a valid remote error. */
            val status = fixture.client.status()
            assertEquals(WifiState.CONNECTED, status.state)
            assertEquals(0, fixture.transport.disconnectCount)
        } finally {
            FakeWifiDevice.reset()
        }
        fixture.client.close()
    }

    @Test
    fun cancelOperationIdentityMismatchIsRejected() = runTest {
        val fixture = wifiFixture(this)
        FakeWifiDevice.operationIdOverride = 99L
        try {
            assertTrue(
                runCatching { fixture.client.cancelOperation(9) }
                    .exceptionOrNull() is LinkException.Protocol,
            )
        } finally {
            FakeWifiDevice.reset()
        }
        /* Semantic identity failures retire the session. */
        assertTrue(fixture.transport.disconnectCount > 0)
        fixture.client.close()
    }

    @Test
    fun disallowedStatusForTheMethodRetiresTheSession() = runTest {
        val fixture = wifiFixture(this)
        /* NOT_FOUND is not allowed for start_scan. */
        FakeWifiDevice.startScanStatus = LinkError.NOT_FOUND
        try {
            assertTrue(runCatching { fixture.client.startScan() }.exceptionOrNull() is LinkException.Protocol)
        } finally {
            FakeWifiDevice.reset()
        }
        /* The unexpected status retires the cached connection; the next call
         * reconnects. */
        assertTrue(fixture.transport.disconnectCount > 0)
        fixture.client.close()
    }

    @Test
    fun internalOnWifiMethodRetiresTheSession() = runTest {
        val fixture = wifiFixture(this)
        FakeWifiDevice.getStatusStatus = LinkError.INTERNAL
        try {
            val error = runCatching { fixture.client.status() }.exceptionOrNull()
            assertTrue(error is WifiRemoteException)
            assertEquals(LinkError.INTERNAL, (error as WifiRemoteException).status)
        } finally {
            FakeWifiDevice.reset()
        }
        /* INTERNAL is the device-wide escape hatch: the device is
         * unrecoverable, so the cached session is retired and the next call
         * reconnects and re-checks the public link state. */
        assertTrue(fixture.transport.disconnectCount > 0)
        fixture.client.close()
    }

    @Test
    fun internalEscapeHatchIsAdmittedForCoreOperationMethods() = runTest {
        val fixture = wifiFixture(this)
        /* GetOperation's allowed_statuses does not list INTERNAL; the escape
         * hatch must admit it instead of flagging "unexpected status". */
        FakeWifiDevice.getOperationStatus = LinkError.INTERNAL
        try {
            val error = runCatching { fixture.client.operation(1) }.exceptionOrNull()
            assertTrue(error is WifiRemoteException)
            assertEquals(LinkError.INTERNAL, (error as WifiRemoteException).status)
        } finally {
            FakeWifiDevice.reset()
        }
        assertTrue(fixture.transport.disconnectCount > 0)
        fixture.client.close()
    }

    @Test
    fun operationIdentityMismatchIsRejected() = runTest {
        val fixture = wifiFixture(this)
        FakeWifiDevice.operationIdOverride = 99L
        try {
            assertTrue(runCatching { fixture.client.operation(1) }.exceptionOrNull() is LinkException.Protocol)
        } finally {
            FakeWifiDevice.reset()
        }
        /* Semantic identity failures retire the session. */
        assertTrue(fixture.transport.disconnectCount > 0)
        fixture.client.close()
    }

    @Test
    fun pendingOperationPollsUntilTerminalUnderVirtualTime() = runTest {
        val fixture = wifiFixture(this)
        FakeWifiDevice.pendingPolls = 2
        try {
            val result = fixture.client.awaitWifiResult(2)
            assertEquals(WifiState.CONNECTED, result?.state)
        } finally {
            FakeWifiDevice.reset()
        }
        fixture.client.close()
    }

    @Test
    fun pendingOperationTimesOutAfterTheDeadline() = runTest {
        val fixture = wifiFixture(this, deadlineMillis = 5_000)
        FakeWifiDevice.pendingPolls = 100
        try {
            assertTrue(
                runCatching { fixture.client.awaitWifiResult(2) }
                    .exceptionOrNull() is LinkException.Protocol,
            )
        } finally {
            FakeWifiDevice.reset()
        }
        fixture.client.close()
    }

    private suspend fun wifiFixture(
        scope: TestScope,
        deadlineMillis: Long = 60_000L,
    ): WifiFixture {
        val longTerm = (0x20..0x2f).map { it.toByte() }.toByteArray()
        val device = FakeDeviceLinkDevice(longTerm) { channel, plaintext ->
            FakeWifiDevice.handle(channel, plaintext)
        }
        val transport = FakeLinkTransport(device).also {
            it.bindable = false
            it.publicDiscovery = false
            it.authorized = true
        }
        val journal = BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = 7,
            credentialId = ByteArray(16) { 1 },
            wrappedCredential = longTerm,
            expiresAtMillis = 120_000,
            nowMillis = 0,
        ).markCommitInFlight(0).markCommitted(ByteArray(16) { 3 }, 1)
        val store = FakeJournalStore()
        store.save(journal)
        val client = WifiClient(
            transportFactory = { transport },
            vault = FakeCredentialVault(),
            journalStore = store,
            operationDeadlineMillis = deadlineMillis,
            monotonicClock = { scope.testScheduler.currentTime },
        )
        client.setEnabledMethods((1..8).toSet())
        return WifiFixture(client, transport, journal, store)
    }

    private data class WifiFixture(
        val client: WifiClient,
        val transport: FakeLinkTransport,
        val journal: BindingJournal,
        val store: FakeJournalStore,
    )

    private object FakeWifiDevice {
        @Volatile
        var startScanStatus: LinkError? = null

        /** When set, Core `GetOperation` (method 6) answers this status. */
        @Volatile
        var getOperationStatus: LinkError? = null

        /** When set, Wi-Fi `GetStatus` (method 1) answers this status. */
        @Volatile
        var getStatusStatus: LinkError? = null

        @Volatile
        var operationIdOverride: Long? = null

        /** Operations that report RUNNING until this many polls elapse. */
        @Volatile
        var pendingPolls: Int = 0

        /** Wi-Fi methods the fake manifest publishes. */
        @Volatile
        var publishedWifiMethods: Set<Int> = (1..8).toSet()

        @Volatile
        private var pollCount = 0

        fun reset() {
            startScanStatus = null
            getOperationStatus = null
            getStatusStatus = null
            operationIdOverride = null
            pendingPolls = 0
            pollCount = 0
            publishedWifiMethods = (1..8).toSet()
        }

        fun handle(channel: LinkChannel, plaintext: ByteArray): ByteArray {
            if (channel == LinkChannel.SESSION) {
                /* WifiClient fetches the manifest over the session channel
                 * after every fresh bootstrap. */
                val sessionHeader = ApplicationHeader.parse(
                    plaintext.copyOfRange(0, ApplicationHeader.BYTES),
                    ApplicationHeader.KIND_REQUEST,
                )
                if (sessionHeader.domainId == LinkConstants.CORE_DOMAIN_ID &&
                    sessionHeader.methodId == LinkConstants.METHOD_GET_MANIFEST
                ) {
                    return respond(sessionHeader, Manifest.encode(wifiManifest()))
                }
                throw LinkException.Protocol("unexpected session method ${sessionHeader.methodId}")
            }
            if (channel != LinkChannel.CONTROL) {
                throw LinkException.Protocol("wifi methods run on the control channel")
            }
            val header = ApplicationHeader.parse(
                plaintext.copyOfRange(0, ApplicationHeader.BYTES),
                ApplicationHeader.KIND_REQUEST,
            )
            val body = plaintext.copyOfRange(ApplicationHeader.BYTES, plaintext.size)
            return when {
                header.domainId == LinkConstants.CORE_DOMAIN_ID && header.methodId == 6 ->
                    getOperationStatus?.let { respond(header, it, ByteArray(0)) }
                        ?: respond(header, OperationStatus.encode(coreOperation(OperationRequest.decode(body).operationId)))
                header.domainId == LinkConstants.CORE_DOMAIN_ID && header.methodId == 7 ->
                    respond(
                        header,
                        OperationStatus.encode(
                            canceledStatus(operationIdOverride ?: 9L),
                        ),
                    )
                header.domainId == LinkConstants.WIFI_DOMAIN_ID -> wifiMethod(header, body)
                else -> throw LinkException.Protocol("unknown domain ${header.domainId}")
            }
        }

        private fun wifiMethod(header: ApplicationHeader.Header, body: ByteArray): ByteArray =
            when (header.methodId) {
                1 -> getStatusStatus?.let { respond(header, it, ByteArray(0)) }
                    ?: respond(header, WifiStatus.encode(connectedStatus()))
                2 -> {
                    StartScanRequest.decode(body)
                    startScanStatus?.let {
                        return respond(header, it, ByteArray(0))
                    }
                    respond(header, OperationAccepted.encode(OperationAccepted(1)))
                }                3 -> respond(
                    header,
                    ScanResults.encode(
                        ScanResults(
                            generation = 1,
                            page = 0,
                            networks = listOf(
                                WifiNetwork(
                                    ssid = "MT".toByteArray(),
                                    rssi = -42,
                                    channel = 1,
                                    security = WifiSecurity.PERSONAL,
                                    saved = false,
                                ),
                            ),
                            hasMore = false,
                            truncated = false,
                        ),
                    ),
                )
                4 -> {
                    val request = SetCredentialsRequest.decode(body)
                    assertEquals(1L, request.clientSyncId)
                    respond(header, OperationAccepted.encode(OperationAccepted(2)))
                }
                5 -> respond(header, OperationAccepted.encode(OperationAccepted(3)))
                6 -> respond(header, OperationAccepted.encode(OperationAccepted(4)))
                7 -> respond(header, OperationAccepted.encode(OperationAccepted(5)))
                8 -> respond(header, OperationAccepted.encode(OperationAccepted(6)))
                else -> throw LinkException.Protocol("unknown wifi method ${header.methodId}")
            }

        private fun coreOperation(operationId: Long): OperationStatus {
            val actualId = operationIdOverride ?: operationId
            return if (actualId == 2L) {
                if (pendingPolls > 0) {
                    pollCount++
                    pendingPolls--
                    OperationStatus(
                        operationId = actualId,
                        domainId = LinkConstants.WIFI_DOMAIN_ID,
                        methodId = 4,
                        state = OperationState.RUNNING,
                        error = LinkError.OK,
                        resultPayload = null,
                    )
                } else {
                    OperationStatus(
                        operationId = actualId,
                        domainId = LinkConstants.WIFI_DOMAIN_ID,
                        methodId = 4,
                        state = OperationState.SUCCEEDED,
                        error = LinkError.OK,
                        resultPayload = WifiStatus.encode(connectedStatus()),
                    )
                }
            } else {
                OperationStatus(
                    operationId = actualId,
                    domainId = LinkConstants.WIFI_DOMAIN_ID,
                    methodId = 2,
                    state = OperationState.SUCCEEDED,
                    error = LinkError.OK,
                    resultPayload = null,
                )
            }
        }

        private fun canceledStatus(operationId: Long = 9L): OperationStatus = OperationStatus(
            operationId = operationId,
            domainId = LinkConstants.WIFI_DOMAIN_ID,
            methodId = 4,
            state = OperationState.CANCELED,
            error = LinkError.OK,
            resultPayload = null,
        )

        private fun connectedStatus(): WifiStatus = WifiStatus(
            generation = 1,
            state = WifiState.CONNECTED,
            failure = WifiFailure.NONE,
            ssid = "MT".toByteArray(),
            hasIpv4 = true,
            savedProfile = true,
            profilePersisted = true,
            autoConnect = true,
            manualHold = false,
            profileRevision = 1,
            appliedClientSyncId = 1,
        )

        private fun wifiManifest(): Manifest = Manifest(
            protocolVersion = com.microtech.link.tlv.ProtocolVersion(2, 0),
            profileVersion = com.microtech.link.tlv.ProtocolVersion(2, 0),
            framing = com.microtech.link.tlv.FramingLimits(1, 8, 498, 4096, 1024, 3072),
            security = com.microtech.link.tlv.SecurityRequirements(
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
                com.microtech.link.tlv.DomainDescriptor(
                    domainId = 0,
                    major = 2,
                    minor = 0,
                    methods = (1..7).map {
                        com.microtech.link.tlv.MethodDescriptor(
                            it,
                            permissionId = when (it) {
                                1, 2, 5, 6 -> LinkConstants.PERMISSION_CORE_READ
                                3, 4 -> LinkConstants.PERMISSION_CORE_BIND
                                else -> LinkConstants.PERMISSION_CORE_OPERATE
                            },
                            asynchronous = false,
                            maximumRequestBytes = when (it) {
                                1, 2 -> 0
                                3 -> 80
                                4 -> 64
                                5 -> 20
                                else -> 32
                            },
                            maximumResponseBytes = when (it) {
                                1, 2 -> 1005
                                3, 4, 5 -> 256
                                else -> 3072
                            },
                        )
                    },
                ),
                com.microtech.link.tlv.DomainDescriptor(
                    domainId = LinkConstants.WIFI_DOMAIN_ID,
                    major = LinkConstants.WIFI_DOMAIN_MAJOR,
                    minor = 0,
                    methods = publishedWifiMethods.map {
                        com.microtech.link.tlv.MethodDescriptor(
                            it,
                            permissionId = when (it) {
                                1, 3 -> LinkConstants.PERMISSION_WIFI_READ
                                2 -> LinkConstants.PERMISSION_WIFI_SCAN
                                else -> LinkConstants.PERMISSION_WIFI_WRITE
                            },
                            asynchronous = it in setOf(2, 4, 5, 6, 7, 8),
                            maximumRequestBytes = when (it) {
                                1 -> 0
                                2 -> 8
                                3 -> 32
                                4 -> 160
                                8 -> 8
                                else -> 0
                            },
                            maximumResponseBytes = when (it) {
                                1 -> 256
                                2, 4, 5, 6, 7, 8 -> 16
                                else -> 768
                            },
                        )
                    },
                ),
            ),
        )

        private fun respond(header: ApplicationHeader.Header, body: ByteArray): ByteArray =
            respond(header, LinkError.OK, body)

        private fun respond(
            header: ApplicationHeader.Header,
            status: LinkError,
            body: ByteArray,
        ): ByteArray {
            val responseHeader = ApplicationHeader.encodeResponse(
                domainId = header.domainId,
                domainMajor = header.domainMajor,
                methodId = header.methodId,
                callId = header.callId,
                bootId = header.bootId,
            )
            return responseHeader + byteArrayOf((status.value and 0xff).toByte(), 0) + body
        }
    }
}
