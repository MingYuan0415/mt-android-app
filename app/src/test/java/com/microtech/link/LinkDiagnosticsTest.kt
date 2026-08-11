package com.microtech.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LinkDiagnosticsTest {
    @Test
    fun formatterEmitsOnlyAllowlistedFields() {
        val message = LinkDiagnosticEvent(
            operation = LinkDiagnosticOperation.RECOVER,
            stage = LinkDiagnosticStage.SNAPSHOT,
            domain = LinkErrorDomain.PROTOCOL,
            reason = LinkDiagnosticReason.CONTRACT_MISMATCH,
            check = LinkDiagnosticCheck.SNAPSHOT_EVENT_SEQUENCE_ZERO,
            journalState = LinkDiagnosticJournalState.COMMITTED,
        ).toLogMessage()

        assertEquals(
            "operation_failure operation=recover stage=snapshot domain=protocol " +
                "reason=contract_mismatch check=snapshot_event_sequence_zero journal=committed",
            message,
        )
        listOf(
            "AA:BB:CC:DD:EE:FF",
            "782r",
            "00112233445566778899aabbccddeeff",
            "boot_id",
            "request_id",
        ).forEach { secret -> assertFalse(message.contains(secret)) }
    }
}
