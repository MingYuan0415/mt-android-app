package com.microtech.link

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LinkSessionDiagnosticTest {
    @Test
    fun bootstrapCompletesAgainstFakeDevice() = runTest {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        val device = FakeDeviceLinkDevice(password) { _, plaintext ->
            plaintext
        }
        val transport = FakeLinkTransport(device)
        val session = LinkSession(transport)
        try {
            session.bootstrap(password)
        } finally {
            session.close()
        }
    }

    @Test
    fun protectedRequestRoundTripsAgainstFakeDevice() = runTest {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        var observedChannel: LinkChannel? = null
        val device = FakeDeviceLinkDevice(password) { channel, plaintext ->
            observedChannel = channel
            plaintext
        }
        val transport = FakeLinkTransport(device)
        val session = LinkSession(transport)
        try {
            session.bootstrap(password)
            val payload = "hello".toByteArray()
            val response = session.request(LinkChannel.SESSION, payload)
            check(response.contentEquals(payload)) { "echo mismatch" }
            assertEquals(LinkChannel.SESSION, observedChannel)
        } finally {
            session.close()
        }
    }

    @Test
    fun indicationFailureClosesProtectedSession() = runTest {
        val (session, transport) = protectedEchoSession()
        try {
            transport.failNextExchange = LinkException.InvalidWire("indication timeout")
            assertTrue(
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(1)) }
                    .exceptionOrNull() is LinkException.InvalidWire,
            )
            assertTrue(
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(2)) }
                    .exceptionOrNull() is LinkException.InvalidWire,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun closeWhileResponseIsPendingRejectsTheOldResponse() = runTest {
        val (session, transport) = protectedEchoSession()
        val responseGate = CompletableDeferred<Unit>()
        transport.exchangeResponseGate = responseGate
        try {
            supervisorScope {
                val request = async {
                    session.request(LinkChannel.SESSION, byteArrayOf(1))
                }
                runCurrent()
                assertNull(transport.exchangeResponseGate)

                session.close()
                responseGate.complete(Unit)

                assertTrue(request.awaitFailure() is LinkException.InvalidWire)
            }
        } finally {
            responseGate.complete(Unit)
            session.close()
        }
    }

    @Test
    fun queuedRequestDoesNotSendAfterSessionIsClosed() = runTest {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        var protectedExchangeCount = 0
        val device = FakeDeviceLinkDevice(password) { _, plaintext ->
            protectedExchangeCount++
            plaintext
        }
        val transport = FakeLinkTransport(device)
        val session = LinkSession(transport)
        val responseGate = CompletableDeferred<Unit>()
        try {
            session.bootstrap(password)
            transport.exchangeResponseGate = responseGate
            supervisorScope {
                val activeRequest = async {
                    session.request(LinkChannel.SESSION, byteArrayOf(1))
                }
                val queuedRequest = async {
                    session.request(LinkChannel.SESSION, byteArrayOf(2))
                }
                runCurrent()
                assertNull(transport.exchangeResponseGate)
                assertEquals(1, protectedExchangeCount)

                session.close()
                responseGate.complete(Unit)

                assertTrue(activeRequest.awaitFailure() is LinkException.InvalidWire)
                assertTrue(queuedRequest.awaitFailure() is LinkException.InvalidWire)
                assertEquals(1, protectedExchangeCount)
            }
        } finally {
            responseGate.complete(Unit)
            session.close()
        }
    }

    @Test
    fun transportCancellationIsNotReclassified() = runTest {
        val (session, transport) = protectedEchoSession()
        val cancellation = CancellationException("transport cancelled")
        try {
            transport.failNextExchange = cancellation
            val failure = runCatching {
                session.request(LinkChannel.SESSION, byteArrayOf(1))
            }.exceptionOrNull()

            assertSame(cancellation, failure)
            assertTrue(
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(2)) }
                    .exceptionOrNull() is LinkException.InvalidWire,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun unknownProtectedResponseTypeClosesSession() = runTest {
        val (session, transport) = protectedEchoSession()
        try {
            transport.mutateNextResponse = { response ->
                response.copyOf().also { it[0] = 0x7f }
            }
            assertTrue(
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(1)) }
                    .exceptionOrNull() is LinkException.Protocol,
            )
            assertTrue(
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(2)) }
                    .exceptionOrNull() is LinkException.InvalidWire,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun requestIdExhaustionClosesSessionBeforeReuse() = runTest {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        val device = FakeDeviceLinkDevice(password) { _, plaintext -> plaintext }
        val session = LinkSession(FakeLinkTransport(device)) { ULong.MAX_VALUE.toLong() }
        try {
            session.bootstrap(password)
            assertEquals(ULong.MAX_VALUE.toLong(), session.nextRequestId())
            assertTrue(
                runCatching { session.nextRequestId() }
                    .exceptionOrNull() is LinkException.SessionExhausted,
            )
            assertTrue(
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(1)) }
                    .exceptionOrNull() is LinkException.InvalidWire,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun eachBootstrapResetsTheRequestIdSeed() = runTest {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        val device = FakeDeviceLinkDevice(password) { _, plaintext -> plaintext }
        val seeds = mutableListOf(7L, 11L)
        val session = LinkSession(FakeLinkTransport(device)) { seeds.removeAt(0) }
        try {
            session.bootstrap(password)
            assertEquals(7L, session.nextRequestId())

            session.bootstrap(password)
            assertEquals(11L, session.nextRequestId())
        } finally {
            session.close()
        }
    }

    @Test
    fun bootstrapWithQrPopPassword() = runTest {
        val qr = com.microtech.link.qr.LinkQrParser.parse(
            "{\"ver\":\"link-v1\",\"name\":\"MT\"," +
                "\"service\":\"3e203192-b4bb-4e59-a28a-3d1157854ea3\"," +
                "\"discriminator\":\"782r\",\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"expires_in_ms\":600000}",
        )
        val pop = qr.popCopy()
        try {
            val device = FakeDeviceLinkDevice(pop) { _, plaintext ->
                plaintext
            }
            val transport = FakeLinkTransport(device)
            val session = LinkSession(transport)
            try {
                session.bootstrap(pop)
            } finally {
                session.close()
            }
        } finally {
            pop.fill(0)
            qr.close()
        }
    }

    @Test
    fun security2DirectAgainstFakeDevice() {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        val device = FakeDeviceLinkDevice(password) { _, plaintext ->
            plaintext
        }
        val client = com.microtech.link.security.Security2(
            "microtech".toByteArray(),
            password,
            1,
        )
        try {
            var previous: ByteArray? = null
            while (true) {
                val request = client.getNextRequestInSession(previous)
                previous?.fill(0)
                previous = null
                if (request == null) break
                val response = device.exchange(
                    LinkChannel.SESSION,
                    byteArrayOf(LinkConstants.SESSION_TRANSPORT_HANDSHAKE.toByte()) + request,
                )
                previous = response.copyOfRange(1, response.size)
                val sessionData = com.microtech.link.security.proto.SessionData.parseFrom(previous)
                if (sessionData.sec2.hasSr1()) {
                    assertEquals(64, sessionData.sec2.sr1.deviceProof.size())
                }
                response.fill(0)
            }
        } finally {
            client.close()
        }
    }

    private suspend fun protectedEchoSession(): Pair<LinkSession, FakeLinkTransport> {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        val device = FakeDeviceLinkDevice(password) { _, plaintext -> plaintext }
        val transport = FakeLinkTransport(device)
        val session = LinkSession(transport)
        session.bootstrap(password)
        return session to transport
    }

    private suspend fun <T> kotlinx.coroutines.Deferred<T>.awaitFailure(): Throwable =
        runCatching { await() }.exceptionOrNull()
            ?: error("request unexpectedly completed successfully")
}
