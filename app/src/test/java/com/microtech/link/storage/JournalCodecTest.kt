package com.microtech.link.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class JournalCodecTest {
    @Test
    fun roundTripsEveryJournalState() {
        val journals = listOf(
            BindingJournal.NONE,
            prepare(),
            prepare().markCommitInFlight(2_000),
            prepare().markCommitInFlight(2_000).markCommitted(authId(0x40), 3_000),
            prepare().markCommitInFlight(2_000).markRecoveryBlocked(3_000),
        )
        for (journal in journals) {
            val decoded = JournalCodec.decode(JournalCodec.encode(journal))
            assertEquals(journal.state, decoded.state)
            assertEquals(journal.bootId, decoded.bootId)
            assertEquals(journal.authorizationTxnId, decoded.authorizationTxnId)
            assertArrayEquals(journal.credentialId, decoded.credentialId)
            assertArrayEquals(journal.wrappedCredential, decoded.wrappedCredential)
            assertArrayEquals(
                journal.deviceAuthorizationId ?: ByteArray(0),
                decoded.deviceAuthorizationId ?: ByteArray(0),
            )
            assertEquals(journal.expiresAtMillis ?: 0L, decoded.expiresAtMillis ?: 0L)
            assertEquals(journal.updatedAtMillis, decoded.updatedAtMillis)
        }
    }

    @Test
    fun roundTripsNullOptionalFields() {
        val decoded = JournalCodec.decode(JournalCodec.encode(BindingJournal.NONE))
        assertNull(decoded.deviceAuthorizationId)
        assertNull(decoded.expiresAtMillis)
    }

    @Test
    fun rejectsTruncatedCorruptAndUnknownVersions() {
        val encoded = JournalCodec.encode(prepare())
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(encoded.copyOf(encoded.size - 1))
        }
        val badMagic = encoded.copyOf()
        badMagic[0] = 'X'.code.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(badMagic)
        }
        val badVersion = encoded.copyOf()
        badVersion[4] = 99
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(badVersion)
        }
        val trailing = encoded + byteArrayOf(0)
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(trailing)
        }
        val unknownState = encoded.copyOf()
        unknownState[5] = 99
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(unknownState)
        }
    }

    @Test
    fun persistedStateCodesAreStable() {
        assertEquals(0, JournalCodec.encode(BindingJournal.NONE)[5].toInt())
        assertEquals(1, JournalCodec.encode(prepare())[5].toInt())
        assertEquals(2, JournalCodec.encode(prepare().markCommitInFlight(2_000))[5].toInt())
        assertEquals(
            3,
            JournalCodec.encode(
                prepare().markCommitInFlight(2_000).markCommitted(authId(0x40), 3_000),
            )[5].toInt(),
        )
        assertEquals(
            4,
            JournalCodec.encode(
                prepare().markCommitInFlight(2_000).markRecoveryBlocked(3_000),
            )[5].toInt(),
        )
    }

    @Test
    fun rejectsStructurallyValidButSemanticallyCorruptState() {
        val emptyAsCommitted = JournalCodec.encode(BindingJournal.NONE)
        emptyAsCommitted[5] = BindingJournalState.COMMITTED.persistedCode.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(emptyAsCommitted)
        }

        val preparedAsCommitted = JournalCodec.encode(prepare())
        preparedAsCommitted[5] = BindingJournalState.COMMITTED.persistedCode.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(preparedAsCommitted)
        }

        val exhaustedRevision = JournalCodec.encode(prepare())
        repeat(7) { offset -> exhaustedRevision[exhaustedRevision.size - 8 + offset] = 0xff.toByte() }
        exhaustedRevision[exhaustedRevision.lastIndex] = 0x7f
        assertThrows(IllegalArgumentException::class.java) {
            JournalCodec.decode(exhaustedRevision)
        }
    }

    private fun prepare(): BindingJournal = BindingJournal.NONE.prepare(
        bootId = 42,
        authorizationTxnId = 7,
        credentialId = (1..16).map { it.toByte() }.toByteArray(),
        wrappedCredential = ByteArray(8) { 9 },
        expiresAtMillis = 10_000,
        nowMillis = 1_000,
    )

    private fun authId(start: Int): ByteArray = (start..start + 15).map { it.toByte() }.toByteArray()
}
