package com.microtech.session

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectScheduleTest {
    @Test
    fun keepAliveDelaysFollowAttemptNumber() {
        assertEquals(0L, ReconnectSchedule.keepAliveDelayMillis(1))
        assertEquals(1_000L, ReconnectSchedule.keepAliveDelayMillis(2))
        assertEquals(1_000L, ReconnectSchedule.keepAliveDelayMillis(5))
        assertEquals(10_000L, ReconnectSchedule.keepAliveDelayMillis(6))
        assertEquals(10_000L, ReconnectSchedule.keepAliveDelayMillis(100))
    }

    @Test
    fun foregroundRecoveryKeepsThreeBackoffSteps() {
        assertEquals(listOf(500L, 1_000L, 2_000L), ReconnectSchedule.FOREGROUND_DELAY_MILLIS)
    }
}
