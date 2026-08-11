package com.microtech.link.framing

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkTransportTimeoutKind
import com.microtech.link.LinkFixtures.jsonObject
import com.microtech.link.hexBytes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkReassemblerTest {
    @Test
    fun mtuBoundariesMatchContractTable() {
        val fixtures = framingFixtures()
        assertJsonKeys(
            fixtures,
            setOf(
                "schema",
                "framing_version",
                "header_bytes",
                "byte_order",
                "flags",
                "mtu_boundaries",
                "valid_frames",
                "invalid_fragments",
            ),
        )
        assertEquals(1, fixtures.getInt("schema"))
        assertEquals(LinkConstants.FRAMING_VERSION, fixtures.getInt("framing_version"))
        assertEquals(LinkConstants.FRAMING_HEADER_BYTES, fixtures.getInt("header_bytes"))
        assertEquals("little", fixtures.getString("byte_order"))
        fixtures.getJSONObject("flags").also { flags ->
            assertJsonKeys(flags, setOf("start", "end"))
            assertEquals(LinkConstants.FLAG_START, flags.getInt("start"))
            assertEquals(LinkConstants.FLAG_END, flags.getInt("end"))
        }
        val boundaries = fixtures.getJSONArray("mtu_boundaries")
        assertEquals(EXPECTED_MTU_BOUNDARIES, boundaries.intValues("att_mtu"))
        for (index in 0 until boundaries.length()) {
            val boundary = boundaries.getJSONObject(index)
            assertJsonKeys(
                boundary,
                setOf("att_mtu", "write_value_bytes", "framing_payload_bytes"),
            )
            val mtu = boundary.getInt("att_mtu")
            assertEquals(boundary.getInt("write_value_bytes"), LinkConstants.writeValueBytes(mtu))
            assertEquals(
                boundary.getInt("framing_payload_bytes"),
                LinkConstants.framingPayloadBytes(mtu),
            )
        }
    }

    @Test
    fun reassemblesEveryValidFrameFixture() {
        val fixtures = framingFixtures()
        val cases = fixtures.getJSONArray("valid_frames")
        assertEquals(EXPECTED_VALID_FRAME_IDS, cases.ids())
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            assertJsonKeys(
                fixture,
                setOf("id", "frame_id", "total_length", "max_att_mtu", "values"),
            )
            val reassembler = LinkReassembler(CAPACITY)
            var now = 0L
            val values = fixture.getJSONArray("values")
            var result: LinkReassembly = LinkReassembly.InProgress
            for (valueIndex in 0 until values.length()) {
                val value = values.getString(valueIndex).hexBytes()
                assertTrue(value.size <= LinkConstants.writeValueBytes(fixture.getInt("max_att_mtu")))
                val frame = LinkFrameCodec.parse(value)
                assertEquals(fixture.getInt("frame_id"), frame.frameId)
                assertEquals(fixture.getInt("total_length"), frame.totalLength)
                assertEquals(fixtures.getInt("framing_version"), frame.version)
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
        val fixtures = framingFixtures()
        val cases = fixtures.getJSONArray("invalid_fragments")
        assertEquals(EXPECTED_INVALID_FRAGMENT_IDS, cases.ids())
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            assertJsonKeys(fixture, setOf("id", "max_att_mtu", "values"))
            val reassembler = LinkReassembler(CAPACITY)
            val values = fixture.getJSONArray("values")
            val failure = runCatching {
                var now = 0L
                for (valueIndex in 0 until values.length()) {
                    val value = values.getString(valueIndex).hexBytes()
                    assertTrue(
                        value.size <= LinkConstants.writeValueBytes(fixture.getInt("max_att_mtu")),
                    )
                    reassembler.accept(value, now)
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

    private fun framingFixtures(): JSONObject = jsonObject("/framing/framing-v1.json")

    private fun assertJsonKeys(json: JSONObject, expected: Set<String>) {
        assertEquals(expected, json.keysSet())
    }

    private fun JSONObject.keysSet(): Set<String> = buildSet {
        val names = keys()
        while (names.hasNext()) add(names.next())
    }

    private fun JSONArray.ids(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { getJSONObject(it).getString("id") }

    private fun JSONArray.intValues(field: String): Set<Int> =
        (0 until length()).mapTo(linkedSetOf()) { getJSONObject(it).getInt(field) }

    private companion object {
        const val CAPACITY = 4_096
        const val TWO_FRAGMENT_FIRST = "010101000d000000414141414141414141414141"
        const val TWO_FRAGMENT_SECOND = "010201000d000c0042"
        val EXPECTED_MTU_BOUNDARIES = setOf(23, 185, 498)
        val EXPECTED_VALID_FRAME_IDS = setOf(
            "single-fragment",
            "two-fragment",
            "three-fragment",
            "max-payload-487",
            "exact-duplicate-accepted",
        )
        val EXPECTED_INVALID_FRAGMENT_IDS = setOf(
            "zero-frame-id",
            "unknown-flag-bit",
            "gap-between-fragments",
            "overlap-conflicting",
            "exceeds-total-length",
            "unexpected-start",
            "changed-total-length",
            "unsupported-framing-version",
            "truncated-header",
            "zero-length-value",
            "zero-total-length",
        )
    }
}
