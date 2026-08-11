package com.microtech.link

import com.microtech.link.contract.v1.Request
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

    @Test
    fun signedLongBitPatternsRoundTripThroughProtobufUint64() {
        for (requestId in listOf(Long.MAX_VALUE, Long.MIN_VALUE, -1L)) {
            val encoded = Request.newBuilder()
                .setRequestId(requestId)
                .build()
                .toByteArray()

            assertEquals(requestId, Request.parseFrom(encoded).requestId)
        }
    }
}
