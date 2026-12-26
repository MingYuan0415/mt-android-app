package com.microtech.link.network

import com.microtech.link.stream.bytes
import com.microtech.link.stream.vectors
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProtocolTest {
    private val golden = vectors("network")

    @Test
    fun controlUsesTheBindingOrderOfOpenAndLittleEndianCounters() {
        val value = golden.bytes("snapshot")
        val device = requireNotNull(NetworkProtocol.snapshot(value))
        assertEquals(UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f"), device.binding)
        assertEquals(0x10203040, device.generation)
        assertEquals(7, device.request)
        assertEquals(NetworkRoute.PHONE, device.route)
        assertArrayEquals(golden.bytes("state"), NetworkProtocol.state(device, true, true))
        assertArrayEquals(golden.bytes("reject"), NetworkProtocol.reject(device, NetworkError.BUSY))
        assertArrayEquals(golden.bytes("time"), NetworkProtocol.time(device, 1735689600000L))
        assertArrayEquals(golden.bytes("diagnostic"), NetworkProtocol.diagnostic(device, 1, 100))
        assertEquals(0, NetworkProtocol.state(device, false, true).last().toInt())
        assertNull(NetworkProtocol.snapshot(value.copyOf(26)))
        assertNull(NetworkProtocol.snapshot(value.copyOf().also { it[0] = 2 }))
        assertNull(NetworkProtocol.snapshot(value.copyOf().also { it.fill(0, 17, 21) }))
        assertNull(NetworkProtocol.snapshot(value.copyOf().also { it[25] = 3 }))
        assertNull(NetworkProtocol.snapshot(value.copyOf().also { it[26] = 4 }))
    }

    @Test
    fun goldenFramesRoundTripAcrossSingleByteReads() {
        for (type in FrameType.entries) {
            val original = golden.bytes(type.name.lowercase())
            val frame = NetworkFrame.read(object : ByteArrayInputStream(original) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
            })
            assertEquals(type, frame.type)
            assertEquals(0x1234, frame.id)
            val out = ByteArrayOutputStream()
            frame.write(out)
            assertArrayEquals(original, out.toByteArray())
        }
        val invalid = golden.getJSONArray("invalid")
        repeat(invalid.length()) { i ->
            val bytes = invalid.getString(i).hexToByteArray()
            val input = bytes.inputStream()
            assertThrows("invalid stream $i", IOException::class.java) {
                do {
                    NetworkFrame.read(input)
                } while (input.available() > 0)
            }
        }
    }

    @Test
    fun validatedNamesAndAddressesExcludeLocalAndReservedNetworks() {
        listOf("api.example.com", "DOCS.espressif.com", "www.xn--fiqs8s").forEach { assertTrue(it, validHost(it)) }
        listOf("localhost", "www.local", "www.test", "a.Home.Arpa", "i.internal", ".com", "foo..bar",
            "example.com.", "example.com:443", "127.0.0.1", "127.1", "0x7f.0x1", "a.0213", "::1",
            "[::1]", "a.localhost", "bad_.host", "-web.com", "a-.b", "a.汉字", "a.K", "x".repeat(64) + ".org",
            "name@site.org", "host.com\u0000").forEach { assertFalse(it, validHost(it)) }
        listOf("1.1.1.1", "8.8.8.8", "2606:4700:4700::1111", "64:ff9b::808:808").forEach {
            assertTrue(it, publicAddress(InetAddress.getByName(it)))
        }
        listOf("0.0.0.0", "10.3.1.1", "100.64.1.2", "100.127.3.4", "127.0.0.1", "169.254.169.254",
            "172.31.255.254", "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.0.1", "198.18.0.2",
            "198.19.0.2", "198.51.100.1", "203.0.113.9", "224.0.0.1", "255.255.255.255", "::",
            "::1", "fe80::1", "fd00::2", "ff02::2", "2001:db8::1", "2001::1", "2002:7f00:1::",
            "3fff:1::3", "::ffff:192.168.0.1", "64:ff9b::7f00:1", "64:ff9b:1::1").forEach {
            assertFalse(it, publicAddress(InetAddress.getByName(it)))
        }
    }

    @Test
    fun receiveRingAdvertisesOnlyCompletedSocketWrites() = runBlocking {
        val window = ReceiveWindow()
        val bytes = ByteArray(NetworkProtocol.WINDOW) { it.toByte() }
        val block = ByteArray(5000)
        window.offer(bytes)
        assertEquals(5000, window.read(block))
        assertArrayEquals(bytes.copyOf(5000), block)
        assertThrows(NetworkFailure::class.java) { window.offer(byteArrayOf(1)) }
        assertNull(window.commit(1000))
        assertThrows(NetworkFailure::class.java) { window.offer(byteArrayOf(1)) }
        assertEquals(5000L, window.commit(4000))
        window.offer(bytes.copyOf(5000))
        window.finish()
        val drain = ByteArrayOutputStream()
        while (true) {
            val size = window.read(block)
            if (size < 0) break
            drain.write(block, 0, size)
            window.commit(size)
        }
        assertArrayEquals(bytes.copyOfRange(5000, bytes.size) + bytes.copyOf(5000), drain.toByteArray())
        assertThrows(NetworkFailure::class.java) { window.offer(byteArrayOf(1)) }
        Unit
    }
}
