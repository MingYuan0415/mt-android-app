package com.microtech.link.ble

import com.microtech.link.LinkException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GattStatusTest {
    @Test
    fun securityStatusesBecomeGattSecurityFailures() {
        listOf(0x05, 0x08, 0x0c, 0x0f).forEach { status ->
            val error = gattFailure("descriptor write", status)

            assertTrue(error is LinkException.GattSecurity)
            assertEquals(status, (error as LinkException.GattSecurity).status)
            assertEquals(
                "descriptor write rejected by GATT security (status=$status)",
                error.message,
            )
        }
    }

    @Test
    fun nonSecurityStatusesRemainWireFailures() {
        val error = gattFailure("descriptor write", 0x0e)

        assertTrue(error is LinkException.InvalidWire)
        assertEquals("descriptor write failed with status 14", error.message)
    }
}
