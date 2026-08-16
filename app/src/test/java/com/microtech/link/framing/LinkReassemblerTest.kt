package com.microtech.link.framing

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkTransportTimeoutKind
import com.microtech.link.hexBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkReassemblerTest {
    @Test
    fun reassemblesEveryDocumentedSequence() {
        val cases = listOf(
            listOf("0103010003000000616263") to "abc",
            listOf("010102000300000061", "010002000300010062", "010202000300020063") to "abc",
            listOf("01010200050000006162", "0102020005000200636465") to "abcde",
        )
        for ((fragments, expected) in cases) {
            val reassembler = LinkReassembler(CAPACITY)
            var result: LinkReassembly = LinkReassembly.InProgress
            fragments.forEachIndexed { index, fragment ->
                result = reassembler.accept(fragment.hexBytes(), index.toLong())
            }
            assertEquals(expected, String((result as LinkReassembly.Complete).message))
        }
    }

    @Test
    fun rejectsEveryDocumentedInvalidSequence() {
        val cases = listOf(
            "single-flags-zero" to listOf("010001000100000061"),
            "missing-start" to listOf("010002000300010062"),
            "gap" to listOf("010102000300000061", "010002000300020063"),
            "overlap" to listOf("01010200050000006162", "01000200050001006263"),
            "changed-total" to listOf("01010200050000006162", "010002000600020063"),
            "unexpected-start" to listOf("01010200050000006162", "010102000500020063"),
            "duplicate-nonlatest" to listOf(
                "01010200050000006162",
                "01000200050002006364",
                "01010200050000006162",
            ),
            "reached-total-without-end" to listOf("01010200050000006162", "0100020005000200636465"),
            "wrong-version" to listOf("0203010003000000616263"),
            "reserved-flag" to listOf("0107010003000000616263"),
            "zero-frame-id" to listOf("0103000003000000616263"),
            "zero-total-length" to listOf("010301000000000061"),
            "start-with-nonzero-offset" to listOf("01010100050001006162"),
            "end-before-total" to listOf("01020200050002006162"),
            "zero-length-value" to listOf("0103010000000000"),
            "truncated-header" to listOf("01030100030000"),
        )
        for ((id, fragments) in cases) {
            val reassembler = LinkReassembler(CAPACITY)
            val failure = runCatching {
                fragments.forEachIndexed { index, fragment ->
                    reassembler.accept(fragment.hexBytes(), index.toLong())
                }
            }.exceptionOrNull()
            assertTrue(
                "$id was not rejected",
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
    fun duplicateDoesNotRefreshTheIdleDeadline() {
        val reassembler = LinkReassembler(CAPACITY, idleTimeoutMs = 5_000)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 0)
        assertEquals(LinkReassembly.Duplicate, reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 4_999))

        assertTrue(reassembler.checkIdle(5_000))
        assertFalse(reassembler.isStarted)
    }

    @Test
    fun lateFragmentCannotSilentlyStartANewMessage() {
        val reassembler = LinkReassembler(CAPACITY, idleTimeoutMs = 5_000)
        reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 0)

        val failure = assertThrows(LinkException.TransportTimeout::class.java) {
            reassembler.accept(TWO_FRAGMENT_FIRST.hexBytes(), 5_000)
        }
        assertEquals(LinkTransportTimeoutKind.REASSEMBLY_IDLE, failure.kind)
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

        /* The identical frame is the tombstone duplicate: answered, never
         * delivered twice. */
        assertEquals(
            LinkReassembly.Duplicate,
            reassembler.accept("010301000800000048656c6c6f216d65".hexBytes(), 1),
        )

        /* A different valid START clears the tombstone and may reuse any
         * nonzero frame id. */
        val second = reassembler.accept("010302000800000048656c6c6f216d65".hexBytes(), 2)
        assertTrue((second as LinkReassembly.Complete).message.contentEquals("Hello!me".toByteArray()))
    }

    @Test
    fun completedFrameTombstoneAnswersOnlyTheExactFinalFragment() {
        val reassembler = LinkReassembler(CAPACITY)
        val start = "01010200050000006162".hexBytes()
        val end = "0102020005000200636465".hexBytes()
        reassembler.accept(start, 0)
        val complete = reassembler.accept(end, 1)
        assertEquals("abcde", String((complete as LinkReassembly.Complete).message))

        assertEquals(LinkReassembly.Duplicate, reassembler.accept(end, 2))

        val differentEnd = "010202000500020078797a".hexBytes()
        assertThrows(LinkException.InvalidFrame::class.java) {
            reassembler.accept(differentEnd, 3)
        }
    }

    @Test
    fun completedFrameTombstoneRejectsAChangedTotalLength() {
        val reassembler = LinkReassembler(CAPACITY)
        reassembler.accept("0103010003000000616263".hexBytes(), 0)

        /* Identical frame id, flags, offset, and payload but a different
         * total length is not an exact duplicate. */
        assertThrows(LinkException.InvalidFrame::class.java) {
            reassembler.accept("0103010004000000616263".hexBytes(), 1)
        }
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

    private companion object {
        const val CAPACITY = 4_096
        const val TWO_FRAGMENT_FIRST = "010101000d000000414141414141414141414141"
        const val TWO_FRAGMENT_SECOND = "010201000d000c0042"
    }
}
