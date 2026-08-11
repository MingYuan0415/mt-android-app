package com.microtech.link.ble

import com.microtech.link.LinkChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResponseChannelRoutingTest {
    @Test
    fun routesSessionByCharacteristicIdentity() {
        val sessionTx = Any()
        val controlTx = Any()
        assertEquals(LinkChannel.SESSION, responseChannelFor(sessionTx, sessionTx, controlTx))
    }

    @Test
    fun routesControlByCharacteristicIdentity() {
        val sessionTx = Any()
        val controlTx = Any()
        assertEquals(LinkChannel.CONTROL, responseChannelFor(controlTx, sessionTx, controlTx))
    }

    @Test
    fun ignoresDuplicateInstanceWithSameUuid() {
        val sessionTx = Any()
        val controlTx = Any()
        val duplicate = Any()
        assertNull(responseChannelFor(duplicate, sessionTx, controlTx))
    }

    @Test
    fun ignoresCharacteristicNotBoundToAnActiveChannel() {
        val sessionTx = Any()
        assertNull(responseChannelFor(sessionTx, null, null))
        assertNull(responseChannelFor(Any(), sessionTx, null))
    }
}
