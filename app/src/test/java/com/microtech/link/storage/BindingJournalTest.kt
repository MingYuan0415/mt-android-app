package com.microtech.link.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BindingJournalTest {
    @Test
    fun prepareCreatesPreparedJournalWithValidatedFields() {
        val journal = BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = 7,
            credentialId = credential(1),
            wrappedCredential = ByteArray(8) { 9 },
            expiresAtMillis = 10_000,
            nowMillis = 1_000,
        )
        assertEquals(BindingJournalState.PREPARED, journal.state)
        assertEquals(42L, journal.bootId)
        assertEquals(7L, journal.authorizationTxnId)
        assertArrayEquals(credential(1), journal.credentialId)
        assertArrayEquals(ByteArray(8) { 9 }, journal.wrappedCredential)
        assertNull(journal.deviceAuthorizationId)
        assertEquals(10_000L, journal.expiresAtMillis)
        assertEquals(1_000L, journal.updatedAtMillis)
    }

    @Test
    fun prepareRejectsNonNoneStatesAndExpiredExpiry() {
        val prepared = BindingJournal.NONE.prepare(
            bootId = 1,
            authorizationTxnId = 1,
            credentialId = credential(1),
            wrappedCredential = ByteArray(1) { 1 },
            expiresAtMillis = 10_000,
            nowMillis = 1_000,
        )
        assertThrows(IllegalStateException::class.java) {
            prepared.prepare(
                bootId = 2,
                authorizationTxnId = 2,
                credentialId = credential(2),
                wrappedCredential = ByteArray(1) { 2 },
                expiresAtMillis = 10_000,
                nowMillis = 1_000,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            BindingJournal.NONE.prepare(
                bootId = 1,
                authorizationTxnId = 1,
                credentialId = credential(1),
                wrappedCredential = ByteArray(1) { 1 },
                expiresAtMillis = 1_000,
                nowMillis = 2_000,
            )
        }
    }

    @Test
    fun acceptsIdentifiersWithZeroBytesThatAreNotAllZero() {
        val credential = ByteArray(16) { if (it == 0) 0 else 1 }
        val prepared = BindingJournal.NONE.prepare(
            bootId = 1,
            authorizationTxnId = 1,
            credentialId = credential,
            wrappedCredential = ByteArray(1) { 1 },
            expiresAtMillis = 10_000,
            nowMillis = 0,
        )
        assertEquals(BindingJournalState.PREPARED, prepared.state)
        val authId = ByteArray(16) { if (it == 15) 0 else 1 }
        val committed = prepared.markCommitInFlight(1).markCommitted(authId, 2)
        assertEquals(BindingJournalState.COMMITTED, committed.state)
    }

    @Test
    fun prepareValidatesIdentifiersAndCredentialShape() {
        assertThrows(IllegalArgumentException::class.java) {
            BindingJournal.NONE.prepare(0, 1, credential(1), ByteArray(1) { 1 }, 10_000, 1_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BindingJournal.NONE.prepare(1, 0, credential(1), ByteArray(1) { 1 }, 10_000, 1_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BindingJournal.NONE.prepare(1, 1, ByteArray(16), ByteArray(1) { 1 }, 10_000, 1_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BindingJournal.NONE.prepare(1, 1, ByteArray(8) { 1 }, ByteArray(1) { 1 }, 10_000, 1_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BindingJournal.NONE.prepare(1, 1, credential(1), ByteArray(0), 10_000, 1_000)
        }
    }

    @Test
    fun commitInFlightIsWrittenBeforeSendingCommit() {
        val prepared = prepare()
        val inFlight = prepared.markCommitInFlight(nowMillis = 2_000)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, inFlight.state)
        assertEquals(prepared.authorizationTxnId, inFlight.authorizationTxnId)
        assertArrayEquals(prepared.credentialId, inFlight.credentialId)
        assertEquals(2_000L, inFlight.updatedAtMillis)
    }

    @Test
    fun confirmationRequiredReturnsToPreparedKeepingTransaction() {
        val inFlight = prepare().markCommitInFlight(2_000)
        val retryable = inFlight.markConfirmationRequired(3_000)
        assertEquals(BindingJournalState.PREPARED, retryable.state)
        assertEquals(inFlight.authorizationTxnId, retryable.authorizationTxnId)
        assertArrayEquals(inFlight.credentialId, retryable.credentialId)
    }

    @Test
    fun commitSuccessPersistsAuthorizationId() {
        val inFlight = prepare().markCommitInFlight(2_000)
        val committed = inFlight.markCommitted(deviceAuthorizationId(0x40), nowMillis = 3_000)
        assertEquals(BindingJournalState.COMMITTED, committed.state)
        assertArrayEquals(deviceAuthorizationId(0x40), committed.deviceAuthorizationId)
        assertNull(committed.expiresAtMillis)
    }

    @Test
    fun commitSuccessRequiresA16ByteNonzeroAuthorizationId() {
        val inFlight = prepare().markCommitInFlight(2_000)
        /* The contract fixes device_authorization_id as required, nonzero,
         * exactly 16 bytes; anything else would poison recovery queries. */
        assertThrows(IllegalArgumentException::class.java) {
            inFlight.markCommitted(ByteArray(0), 3_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            inFlight.markCommitted(byteArrayOf(0x01), 3_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            inFlight.markCommitted(ByteArray(16), 3_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            inFlight.markCommitted(ByteArray(128) { 1 }, 3_000)
        }
        val valid = inFlight.markCommitted(deviceAuthorizationId(0x40), 3_000)
        assertEquals(16, valid.deviceAuthorizationId!!.size)
    }

    @Test
    fun abortClearsPreparedAndUnknown() {
        val prepared = prepare()
        assertEquals(BindingJournalState.NONE, prepared.markAborted(9_000).state)
        val inFlight = prepared.markCommitInFlight(2_000)
        assertEquals(BindingJournalState.NONE, inFlight.markAborted(9_000).state)
    }

    @Test
    fun recoveryBlockedKeepsCredentialForUserDecision() {
        val inFlight = prepare().markCommitInFlight(2_000)
        val blocked = inFlight.markRecoveryBlocked(9_000)
        assertEquals(BindingJournalState.RECOVERY_BLOCKED, blocked.state)
        assertArrayEquals(inFlight.credentialId, blocked.credentialId)
        assertEquals(inFlight.wrappedCredential.size, blocked.wrappedCredential.size)
    }

    @Test
    fun clearWorksFromAnyPersistedState() {
        val states = listOf(
            prepare(),
            prepare().markCommitInFlight(2_000),
            prepare().markCommitInFlight(2_000).markCommitted(deviceAuthorizationId(0x40), 3_000),
            prepare().markCommitInFlight(2_000).markRecoveryBlocked(3_000),
        )
        for (journal in states) {
            assertEquals(BindingJournalState.NONE, journal.clear(10_000).state)
        }
    }

    @Test
    fun illegalTransitionsAreRejected() {
        val prepared = prepare()
        val inFlight = prepared.markCommitInFlight(2_000)
        val committed = inFlight.markCommitted(deviceAuthorizationId(0x40), 3_000)
        val blocked = inFlight.markRecoveryBlocked(3_000)

        assertThrows(IllegalStateException::class.java) {
            BindingJournal.NONE.markCommitInFlight(2_000)
        }
        assertThrows(IllegalStateException::class.java) {
            BindingJournal.NONE.markCommitted(deviceAuthorizationId(0x40), 2_000)
        }
        assertThrows(IllegalStateException::class.java) {
            committed.markCommitInFlight(4_000)
        }
        assertThrows(IllegalStateException::class.java) {
            committed.prepare(2, 2, credential(2), ByteArray(1) { 2 }, 10_000, 4_000)
        }
        assertThrows(IllegalStateException::class.java) {
            blocked.markCommitInFlight(4_000)
        }
        assertThrows(IllegalStateException::class.java) {
            BindingJournal.NONE.clear(1_000)
        }
        assertThrows(IllegalStateException::class.java) {
            committed.markConfirmationRequired(4_000)
        }
    }

    @Test
    fun deviceBootChangeDiscardsPreparedOnly() {
        val prepared = prepare().onDeviceBootChanged(newBootId = 99, nowMillis = 4_000)
        assertEquals(BindingJournalState.NONE, prepared.state)

        val inFlight = prepare().markCommitInFlight(2_000)
            .onDeviceBootChanged(newBootId = 99, nowMillis = 4_000)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, inFlight.state)
        assertEquals(99L, inFlight.bootId)

        val committed = prepare().markCommitInFlight(2_000)
            .markCommitted(deviceAuthorizationId(0x40), 3_000)
            .onDeviceBootChanged(newBootId = 99, nowMillis = 4_000)
        assertEquals(BindingJournalState.COMMITTED, committed.state)
        assertEquals(99L, committed.bootId)
    }

    @Test
    fun transitionsProduceFreshImmutableInstances() {
        val prepared = prepare()
        val inFlight = prepared.markCommitInFlight(2_000)
        assertTrue(inFlight !== prepared)
        assertEquals(BindingJournalState.PREPARED, prepared.state)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, inFlight.state)
        val committed = inFlight.markCommitted(deviceAuthorizationId(0x40), 3_000)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, inFlight.state)
        assertEquals(BindingJournalState.COMMITTED, committed.state)
        assertArrayEquals(committed.credentialId, committed.copyOf().credentialId)
    }

    @Test
    fun revisionStrictlyIncreasesWithinOneMillisecondAndAcrossClockRollback() {
        val prepared = BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = 7,
            credentialId = credential(1),
            wrappedCredential = ByteArray(8) { 9 },
            expiresAtMillis = 10_000,
            nowMillis = 1_000,
        )
        val inFlight = prepared.markCommitInFlight(nowMillis = 1_000)
        val committed = inFlight.markCommitted(
            deviceAuthorizationId = deviceAuthorizationId(0x40),
            nowMillis = 500,
        )

        assertEquals(1_000L, prepared.updatedAtMillis)
        assertEquals(1_001L, inFlight.updatedAtMillis)
        assertEquals(1_002L, committed.updatedAtMillis)
    }

    @Test
    fun ownsSensitiveBuffersAndReturnsDefensiveCopies() {
        val credential = credential(1)
        val wrapped = ByteArray(8) { 9 }
        val prepared = BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = 7,
            credentialId = credential,
            wrappedCredential = wrapped,
            expiresAtMillis = 10_000,
            nowMillis = 1_000,
        )
        credential.fill(0)
        wrapped.fill(0)
        prepared.credentialId.fill(0)
        prepared.wrappedCredential.fill(0)

        assertArrayEquals(credential(1), prepared.credentialId)
        assertArrayEquals(ByteArray(8) { 9 }, prepared.wrappedCredential)

        val authorizationId = deviceAuthorizationId(0x40)
        val committed = prepared.markCommitInFlight(2_000)
            .markCommitted(authorizationId, 3_000)
        authorizationId.fill(0)
        committed.deviceAuthorizationId!!.fill(0)

        assertArrayEquals(deviceAuthorizationId(0x40), committed.deviceAuthorizationId)
    }

    private fun prepare(): BindingJournal = BindingJournal.NONE.prepare(
        bootId = 42,
        authorizationTxnId = 7,
        credentialId = credential(1),
        wrappedCredential = ByteArray(8) { 9 },
        expiresAtMillis = 10_000,
        nowMillis = 1_000,
    )

    private fun credential(start: Int): ByteArray = (start..start + 15).map { it.toByte() }.toByteArray()

    private fun deviceAuthorizationId(start: Int): ByteArray =
        (start..start + 15).map { it.toByte() }.toByteArray()
}
