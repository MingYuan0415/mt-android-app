package com.microtech.link.framing

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures.jsonObject
import com.microtech.link.hexBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkReassemblerTest {
    @Test
    fun mtuBoundariesMatchContractTable() {
        assertEquals(20, LinkConstants.writeValueBytes(23))
        assertEquals(12, LinkConstants.framingPayloadBytes(23))
        assertEquals(182, LinkConstants.writeValueBytes(185))
        assertEquals(174, LinkConstants.framingPayloadBytes(185))
        assertEquals(495, LinkConstants.writeValueBytes(498))
        assertEquals(487, LinkConstants.framingPayloadBytes(498))
    }

    @Test
    fun reassemblesEveryValidFrameFixture() {
        val fixtures = jsonObject("/framing/framing-v1.json")
        val cases = fixtures.getJSONArray("valid_frames")
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            val reassembler = LinkReassembler(CAPACITY)
            var now = 0L
            val values = fixture.getJSONArray("values")
            var result: LinkReassembly = LinkReassembly.InProgress
            for (valueIndex in 0 until values.length()) {
                val value = values.getString(valueIndex).hexBytes()
                assertTrue(value.size <= LinkConstants.writeValueBytes(fixture.getInt("max_att_mtu")))
                result = reassembler.accept(value, now)
                now += 1
            }
            val message = (result as LinkReassembly.Complete).message
            val id = fixture.getString("id")
            assertEquals(id, fixture.getInt("total_length"), message.size)
            assertTrue(id, message.contentEquals(expectedContent(id)))
        }
    }

    @Test
    fun rejectsEveryInvalidFragmentFixture() {
        val fixtures = jsonObject("/framing/framing-v1.json")
        val cases = fixtures.getJSONArray("invalid_fragments")
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            val reassembler = LinkReassembler(CAPACITY)
            val values = fixture.getJSONArray("values")
            val failure = runCatching {
                var now = 0L
                for (valueIndex in 0 until values.length()) {
                    reassembler.accept(values.getString(valueIndex).hexBytes(), now)
                    now += 1
                }
            }.exceptionOrNull()
            assertTrue(
                "fixture ${fixture.getString("id")} was not rejected",
                failure is LinkException.InvalidFrame,
            )
        }
    }

    @Test
    fun idleTimeoutClearsTheSlot() {
        val reassembler = LinkReassembler(CAPACITY, idleTimeoutMs = 5_000)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 0)
        assertTrue(reassembler.isStarted)
        assertFalse(reassembler.checkIdle(4_999))
        assertTrue(reassembler.isStarted)
        assertTrue(reassembler.checkIdle(5_001))
        assertFalse(reassembler.isStarted)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 5_002)
        val result = reassembler.accept(TWO_FRAGMENT_SECOND.hexBytes(), 5_003)
        assertTrue(result is LinkReassembly.Complete)
        assertEquals(13, (result as LinkReassembly.Complete).message.size)
    }

    @Test
    fun exactIdleDeadlineClearsTheSlot() {
        val reassembler = LinkReassembler(CAPACITY, idleTimeoutMs = 5_000)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 0)

        assertTrue(reassembler.checkIdle(5_000))
        assertFalse(reassembler.isStarted)
    }

    @Test
    fun fragmentBeforeOldDeadlineRefreshesAtomicIdleCheck() {
        val reassembler = LinkReassembler(CAPACITY, idleTimeoutMs = 5_000)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 0)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 4_999)

        assertFalse(reassembler.checkIdle(5_000))
        assertTrue(reassembler.isStarted)
        assertTrue(reassembler.checkIdle(9_999))
    }

    @Test
    fun lateFragmentCannotSilentlyStartANewMessage() {
        val reassembler = LinkReassembler(CAPACITY, idleTimeoutMs = 5_000)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 0)

        assertThrows(LinkException.InvalidWire::class.java) {
            reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 5_000)
        }
        assertFalse(reassembler.isStarted)
    }

    @Test
    fun rejectsMessageAboveCapacity() {
        val reassembler = LinkReassembler(capacity = 16)
        val value = LinkFrameCodec.encode(
            LinkFrame(1, LinkConstants.FLAG_START, 1, totalLength = 20, offset = 0, payload = ByteArray(12)),
        )
        assertThrows(LinkException.InvalidFrame::class.java) {
            reassembler.accept(value, 0)
        }
    }

    @Test
    fun rejectsDuplicateWithDifferentBytes() {
        val reassembler = LinkReassembler(CAPACITY)
        reassembler.accept("010101000c00000048656c6c6f21".hexBytes(), 0)
        assertThrows(LinkException.InvalidFrame::class.java) {
            reassembler.accept("010001000c000000776f726c6421".hexBytes(), 1)
        }
    }

    @Test
    fun slotIsReusableAfterCompletion() {
        val reassembler = LinkReassembler(CAPACITY)
        val first = reassembler.accept("010301000800000048656c6c6f216d65".hexBytes(), 0)
        assertTrue((first as LinkReassembly.Complete).message.contentEquals("Hello!me".toByteArray()))
        val second = reassembler.accept("010301000800000048656c6c6f216d65".hexBytes(), 1)
        assertTrue((second as LinkReassembly.Complete).message.contentEquals("Hello!me".toByteArray()))
    }

    @Test
    fun fragmenterRoundTripsAtEveryMtuBoundary() {
        val message = ByteArray(1_000) { index -> index.toByte() }
        for (mtu in listOf(23, 185, 498)) {
            val reassembler = LinkReassembler(CAPACITY)
            val values = LinkFragmenter.fragment(message, frameId = 7, attMtu = mtu)
            assertTrue(values.isNotEmpty())
            for (value in values) {
                assertTrue(value.size <= LinkConstants.writeValueBytes(mtu))
            }
            var result: LinkReassembly = LinkReassembly.InProgress
            for ((index, value) in values.withIndex()) {
                result = reassembler.accept(value, index.toLong())
            }
            assertTrue((result as LinkReassembly.Complete).message.contentEquals(message))
        }
    }

    @Test
    fun fragmenterEmitsSingleFrameWithBothFlags() {
        val values = LinkFragmenter.fragment("Hello".toByteArray(), frameId = 1, attMtu = 23)
        assertEquals(1, values.size)
        val frame = LinkFrameCodec.parse(values.single())
        assertTrue(frame.start)
        assertTrue(frame.end)
        assertEquals(0, frame.offset)
        assertEquals(5, frame.totalLength)
    }

    private fun expectedContent(id: String): ByteArray = when (id) {
        "single-fragment" -> "Hello!me".toByteArray()
        "two-fragment" -> ("A".repeat(12) + "B").toByteArray()
        "three-fragment" -> ("A".repeat(18) + "B".repeat(10) + "CC").toByteArray()
        "max-payload-487" -> ByteArray(487) { 'D'.code.toByte() }
        "exact-duplicate-accepted" -> "Hello!world".toByteArray()
        else -> error("Unexpected fixture $id")
    }

    private companion object {
        const val CAPACITY = 4_096
        const val TWO_FRAGMENT_FIRST = "010101000d000000414141414141414141414141"
        const val TWO_FRAGMENT_SECOND = "010201000d000c0042"
    }
}
