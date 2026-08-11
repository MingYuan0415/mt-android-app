package com.microtech.link.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GattHandlePublicationTest {
    @Test
    fun publishesFirstHandleForCurrentGeneration() {
        assertTrue(canPublishGattHandle(7, 7, null, Any()))
    }

    @Test
    fun acceptsHandleAlreadyPublishedBySynchronousCallback() {
        val gatt = Any()
        assertTrue(canPublishGattHandle(7, 7, gatt, gatt))
    }

    @Test
    fun rejectsHandleAfterConcurrentDisconnectInvalidatesGeneration() {
        assertFalse(canPublishGattHandle(7, 0, null, Any()))
    }

    @Test
    fun rejectsDifferentHandlePublishedByCallback() {
        assertFalse(canPublishGattHandle(7, 7, Any(), Any()))
    }
}
