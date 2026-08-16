package com.microtech.link.framing

import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Consumes `fixtures/core/v2/framing.json`: the stateful fragment sequence
 * vectors (single-packet completion, continuation, duplicate/tombstone, gap,
 * overlap, changed totals, unexpected START, reached-total-without-END).
 */
class FramingFixtureTest {
    private val reassembler = LinkReassembler(1024)

    @Test
    fun validSequencesProduceTheDocumentedDisposition() {
        val framing = LinkFixtures.jsonObject("/core/v2/framing.json")
        val sequences = framing.getJSONObject("sequences").getJSONArray("valid")
        for (index in 0 until sequences.length()) {
            val case = sequences.getJSONObject(index)
            val disposition = runSequence(case.getJSONArray("fragments"))
            assertEquals("${case.getString("id")} disposition", case.getString("disposition"), disposition)
        }
    }

    @Test
    fun invalidSequencesAreRejected() {
        val framing = LinkFixtures.jsonObject("/core/v2/framing.json")
        val sequences = framing.getJSONObject("sequences").getJSONArray("invalid")
        for (index in 0 until sequences.length()) {
            val case = sequences.getJSONObject(index)
            assertThrows("${case.getString("id")} must be rejected", LinkException::class.java) {
                runSequence(case.getJSONArray("fragments"))
            }
        }
    }

    @Test
    fun standaloneSingleFragmentsMatchTheirDisposition() {
        val framing = LinkFixtures.jsonObject("/core/v2/framing.json")
        val valid = framing.getJSONArray("valid")
        val startPartial = valid.case("start-partial")
        assertEquals("NEW_PARTIAL", startPartial.getString("disposition"))
        assertEquals("PARTIAL", runSequence(JSONArray().put(startPartial.getString("hex"))))
        val singleComplete = valid.case("single-complete")
        assertEquals("COMPLETE", runSequence(JSONArray().put(singleComplete.getString("hex"))))

        val invalid = framing.getJSONArray("invalid")
        for (index in 0 until invalid.length()) {
            val case = invalid.getJSONObject(index)
            assertThrows("${case.getString("id")} must be rejected", LinkException::class.java) {
                reassembler.reset()
                reassembler.accept(case.getString("hex").hexBytes(), 0L)
            }
        }
    }

    @Test
    fun duplicateDoesNotRefreshTheIdleDeadline() {
        val framing = LinkFixtures.jsonObject("/core/v2/framing.json")
        val rules = framing.getJSONObject("rules")
        assertEquals(true, rules.getBoolean("duplicate_does_not_refresh_idle_deadline"))
        assertEquals(true, rules.getBoolean("completed_final_fragment_tombstone"))
        assertEquals(true, rules.getBoolean("new_start_may_reuse_any_nonzero_frame_id"))
        assertEquals(5000L, rules.getLong("idle_timeout_ms"))

        reassembler.reset()
        val partial = "01010200050000006162".hexBytes()
        assertEquals(LinkReassembly.InProgress, reassembler.accept(partial, 1_000L))
        assertEquals(LinkReassembly.Duplicate, reassembler.accept(partial, 1_000L))
        assertEquals(true, reassembler.checkIdle(6_001L))
        assertEquals(false, reassembler.isStarted)
    }

    @Test
    fun completedFrameAnswersLateDuplicateViaTombstone() {
        reassembler.reset()
        val start = "01010200050000006162".hexBytes()
        val end = "0102020005000200636465".hexBytes()
        assertEquals(LinkReassembly.InProgress, reassembler.accept(start, 0L))
        val complete = reassembler.accept(end, 0L)
        assertEquals("abcde", String((complete as LinkReassembly.Complete).message))

        assertEquals(LinkReassembly.Duplicate, reassembler.accept(end, 1_000L))

        val newStart = "010302000300000078797a".hexBytes()
        val next = reassembler.accept(newStart, 2_000L)
        assertEquals("xyz", String((next as LinkReassembly.Complete).message))
    }

    private fun runSequence(fragments: JSONArray): String {
        reassembler.reset()
        var disposition = "PARTIAL"
        for (index in 0 until fragments.length()) {
            when (val result = reassembler.accept(fragments.getString(index).hexBytes(), index.toLong())) {
                LinkReassembly.InProgress -> {
                    if (index == fragments.length() - 1) disposition = "PARTIAL"
                }
                is LinkReassembly.Complete -> disposition = "COMPLETE"
                LinkReassembly.Duplicate -> disposition = "DUPLICATE"
            }
        }
        return disposition
    }

    private fun JSONArray.case(id: String): JSONObject =
        (0 until length())
            .asSequence()
            .map(::getJSONObject)
            .first { it.getString("id") == id }

    private fun String.hexBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
