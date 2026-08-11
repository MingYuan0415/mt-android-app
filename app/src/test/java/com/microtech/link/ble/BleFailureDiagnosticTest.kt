package com.microtech.link.ble

import com.microtech.link.LinkException
import com.microtech.link.LinkTransportTimeoutKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BleFailureDiagnosticTest {
    @Test
    fun failureClassificationDoesNotExposeExceptionDetails() {
        val secret = "AA:BB:CC:DD:EE:FF pop=00112233445566778899aabbccddeeff"
        val diagnostic = classifyBleFailure(LinkException.InvalidWire(secret))
        val logValue = diagnostic.name.lowercase()

        assertEquals("invalid_wire", logValue)
        assertFalse(logValue.contains(secret))
    }

    @Test
    fun gattSecurityHasAStableClassification() {
        assertEquals(
            BleFailureDiagnostic.GATT_SECURITY,
            classifyBleFailure(LinkException.GattSecurity(5, "dynamic platform message")),
        )
    }

    @Test
    fun transportTimeoutClassificationPreservesTheTimeoutKind() {
        assertEquals(
            BleFailureDiagnostic.RESPONSE_START_TIMEOUT,
            classifyBleFailure(
                LinkException.TransportTimeout(
                    LinkTransportTimeoutKind.RESPONSE_START,
                    "canary timeout details",
                ),
            ),
        )
    }
}
