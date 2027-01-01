package com.microtech.session

/**
 * Fixed backoff schedule for automatic reconnection. The first keep-alive attempt is immediate,
 * attempts 2-5 wait 1 s after the previous failure, and attempt 6 onward waits 10 s.
 */
internal object ReconnectSchedule {
    const val KEEP_ALIVE_FAST_ATTEMPTS = 5
    const val KEEP_ALIVE_FAST_DELAY_MILLIS = 1_000L
    const val KEEP_ALIVE_SLOW_DELAY_MILLIS = 10_000L
    val FOREGROUND_DELAY_MILLIS = listOf(500L, 1_000L, 2_000L)

    fun keepAliveDelayMillis(attempt: Int): Long = when {
        attempt <= 1 -> 0L
        attempt <= KEEP_ALIVE_FAST_ATTEMPTS -> KEEP_ALIVE_FAST_DELAY_MILLIS
        else -> KEEP_ALIVE_SLOW_DELAY_MILLIS
    }
}
