package com.microtech.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionRequestIdsTest {
    @Test
    fun crossesSignedBoundaryWithoutWrappingWireUint64() {
        val ids = SessionRequestIds { Long.MAX_VALUE }
        ids.reset()

        assertEquals(Long.MAX_VALUE, ids.nextOrNull())
        assertEquals(Long.MIN_VALUE, ids.nextOrNull())
    }

    @Test
    fun closesAllocationBeforeZeroWouldBeReused() {
        val ids = SessionRequestIds { ULong.MAX_VALUE.toLong() }
        ids.reset()

        assertEquals(ULong.MAX_VALUE.toLong(), ids.nextOrNull())
        assertNull(ids.nextOrNull())
    }

    @Test
    fun replacesZeroSeedWithNonzeroId() {
        val ids = SessionRequestIds { 0L }
        ids.reset()
        assertEquals(1L, ids.nextOrNull())
    }
}
