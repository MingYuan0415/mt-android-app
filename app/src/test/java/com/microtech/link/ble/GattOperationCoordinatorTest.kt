package com.microtech.link.ble

import com.microtech.link.LinkException
import com.microtech.link.LinkTransportTimeoutKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GattOperationCoordinatorTest {
    @Test
    fun serializesOperationsAcrossKinds() = runTest {
        val coordinator = GattOperationCoordinator()
        val gatt = Any()
        val firstKey = GattOperationKey(1, gatt, GattOperationKind.READ, Any())
        val secondKey = GattOperationKey(1, gatt, GattOperationKind.WRITE, Any())
        val queued = mutableListOf<GattOperationKind>()

        val first = async {
            coordinator.execute(firstKey, "read", 1_000, {
                queued += GattOperationKind.READ
                true
            }, {})
        }
        val second = async {
            coordinator.execute(secondKey, "write", 1_000, {
                queued += GattOperationKind.WRITE
                true
            }, {})
        }
        runCurrent()
        assertEquals(listOf(GattOperationKind.READ), queued)

        assertTrue(coordinator.complete(firstKey, GattOperationResult.Read(byteArrayOf(1))))
        runCurrent()
        assertEquals(listOf(GattOperationKind.READ, GattOperationKind.WRITE), queued)
        assertTrue(coordinator.complete(secondKey, GattOperationResult.Complete))
        assertTrue(first.await() is GattOperationResult.Read)
        assertEquals(GattOperationResult.Complete, second.await())
    }

    @Test
    fun rejectsWrongGenerationGattAndTarget() = runTest {
        val coordinator = GattOperationCoordinator()
        val gatt = Any()
        val target = Any()
        val key = GattOperationKey(4, gatt, GattOperationKind.READ, target)
        val operation = async {
            coordinator.execute(key, "read", 1_000, { true }, {})
        }
        runCurrent()

        assertFalse(coordinator.complete(key.copy(generation = 3), GattOperationResult.Read(byteArrayOf(1))))
        assertFalse(coordinator.complete(key.copy(gatt = Any()), GattOperationResult.Read(byteArrayOf(1))))
        assertFalse(coordinator.complete(key.copy(target = Any()), GattOperationResult.Read(byteArrayOf(1))))
        assertTrue(coordinator.complete(key, GattOperationResult.Read(byteArrayOf(2))))
        assertEquals(2, (operation.await() as GattOperationResult.Read).value.single().toInt())
    }

    @Test
    fun timeoutQuarantinesBeforeNextOperationCanQueue() = runTest {
        val coordinator = GattOperationCoordinator()
        val gatt = Any()
        val key = GattOperationKey(1, gatt, GattOperationKind.SERVICES)
        var quarantined = false
        var failure: Throwable? = null
        val operation = launch {
            try {
                coordinator.execute(key, "services", 100, { true }) {
                    quarantined = true
                }
            } catch (error: Throwable) {
                failure = error
            }
        }

        advanceTimeBy(101)
        runCurrent()
        assertTrue(quarantined)
        assertTrue(failure is LinkException.TransportTimeout)
        assertEquals(
            LinkTransportTimeoutKind.GATT_COMMAND,
            (failure as LinkException.TransportTimeout).kind,
        )
        operation.join()
        assertFalse(coordinator.complete(key, GattOperationResult.Complete))
    }

    @Test
    fun cancellationQuarantinesAndRejectsLateCallback() = runTest {
        val coordinator = GattOperationCoordinator()
        val gatt = Any()
        val key = GattOperationKey(1, gatt, GattOperationKind.WRITE, Any())
        var quarantined = false
        val operation = async {
            coordinator.execute(key, "write", 1_000, { true }) {
                quarantined = true
            }
        }
        runCurrent()

        operation.cancelAndJoin()
        assertTrue(quarantined)
        assertFalse(coordinator.complete(key, GattOperationResult.Complete))
    }
}
