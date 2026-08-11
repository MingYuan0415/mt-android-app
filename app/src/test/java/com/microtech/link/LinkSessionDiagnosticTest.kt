package com.microtech.link

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
        val device = FakeDeviceLinkDevice(password) { _, plaintext ->
            plaintext
        }
        val transport = FakeLinkTransport(device)
        val session = LinkSession(transport)
        try {
            session.bootstrap(password)
            val payload = "hello".toByteArray()
            val response = session.request(LinkChannel.SESSION, payload)
            check(response.contentEquals(payload)) { "echo mismatch" }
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
}
