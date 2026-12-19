package com.microtech.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WeatherLocationTest {
    private val providers = listOf("fused", "network")

    @Test
    fun newestValidCacheAvoidsWaitingForThrottledProviders() = runTest {
        val result = findWeatherLocation(
            providers,
            cached = { if (it == "fused") WeatherFix(1.0, 2.0, 69_000) else WeatherFix(3.0, 4.0, 68_000) },
            request = { throw AssertionError("A recent cached fix is sufficient") },
        )
        assertEquals(300, result?.latitudeE2)
    }

    @Test
    fun networkFixCancelsStalledFusedRequestAfterStaleCache() = runTest {
        var cancelled = false
        val result = findWeatherLocation(providers, cached = { WeatherFix(1.0, 2.0, 120_001) }) { provider ->
            if (provider == "fused") {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            delay(2_000)
            WeatherFix(3.0, 4.0, 0)
        }
        assertEquals(400, result?.longitudeE2)
        assertTrue(cancelled)
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun missingProviderAndInvalidFixDoNotHideAnotherResult() = runTest {
        val result = findWeatherLocation(providers, cached = { throw IllegalArgumentException() }) { provider ->
            if (provider == "network") return@findWeatherLocation WeatherFix(Double.NaN, 2.0, 0)
            delay(100)
            WeatherFix(1.0, 2.0, 120_000)
        }
        assertEquals(100, result?.latitudeE2)
    }

    @Test
    fun stalledProvidersShareOneDeadline() = runTest {
        val result = findWeatherLocation(providers, cached = { null }) { awaitCancellation() }
        assertNull(result)
        assertEquals(15_000L, currentTime)
    }

    @Test
    fun emptyAndExpiredResultsFinishWithoutWaitingForTimeout() = runTest {
        val result = findWeatherLocation(providers, cached = { null }) { provider ->
            if (provider == "fused") null else WeatherFix(1.0, 2.0, 120_001)
        }
        assertNull(result)
        assertEquals(0L, currentTime)
    }
}
