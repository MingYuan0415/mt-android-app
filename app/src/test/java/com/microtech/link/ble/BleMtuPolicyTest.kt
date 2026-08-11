package com.microtech.link.ble

import com.microtech.link.LinkException
import com.microtech.link.framing.LinkReassembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BleMtuPolicyTest {
    @Test
    fun acceptsContractMtuBounds() {
        assertEquals(23, normalizeNegotiatedMtu(23))
        assertEquals(498, normalizeNegotiatedMtu(498))
    }

    @Test
    fun capsVendorValueAtDeviceLimit() {
        assertEquals(498, normalizeNegotiatedMtu(517))
    }

    @Test
    fun rejectsMtuBelowAttMinimum() {
        assertThrows(LinkException.GattProfile::class.java) { normalizeNegotiatedMtu(22) }
    }

    @Test
    fun advisoryPropertyCheckRequiresEveryBit() {
        assertEquals(true, hasGattProperties(0x12, 0x02))
        assertEquals(true, hasGattProperties(0x12, 0x12))
        assertEquals(false, hasGattProperties(0x02, 0x12))
        assertEquals(false, hasGattProperties(null, 0x02))
    }

    @Test
    fun responseStartDeadlineUsesExactBoundary() {
        val reassembler = LinkReassembler(capacity = 64, idleTimeoutMs = 5_000)
        assertEquals(null, currentExchangeTimeout(reassembler, 15_000, 14_999))
        assertEquals(
            ExchangeTimeout.RESPONSE_START,
            currentExchangeTimeout(reassembler, 15_000, 15_000),
        )
    }
}
