package com.microtech.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionRequestIdsTest {
    @Test
    fun startsContiguousAtOneWithinAnEpoch() {
        val ids = SessionRequestIds()
        ids.reset()

        assertEquals(1L, ids.nextOrNull())
        assertEquals(2L, ids.nextOrNull())
        assertEquals(3L, ids.nextOrNull())
    }

    @Test
    fun restartResetsToTheStartOfTheEpoch() {
        val ids = SessionRequestIds()
        ids.reset()
        assertEquals(1L, ids.nextOrNull())
        assertEquals(2L, ids.nextOrNull())

        ids.reset()
        assertEquals(1L, ids.nextOrNull())
    }

    @Test
    fun closesAllocationAtTheUint32Boundary() {
        val ids = SessionRequestIds(maxId = 5)
        ids.reset()
        assertEquals(1L, ids.nextOrNull())
        assertEquals(2L, ids.nextOrNull())
        assertEquals(3L, ids.nextOrNull())
        assertEquals(4L, ids.nextOrNull())
        assertEquals(5L, ids.nextOrNull())
        assertNull(ids.nextOrNull())
    }
}
