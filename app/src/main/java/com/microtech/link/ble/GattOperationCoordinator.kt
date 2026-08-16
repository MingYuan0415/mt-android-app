package com.microtech.link.ble

import com.microtech.link.LinkException
import com.microtech.link.LinkTransportTimeoutKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

internal enum class GattOperationKind {
    MTU,
    SERVICES,
    READ,
    WRITE,
    DESCRIPTOR_WRITE,
}

internal sealed interface GattOperationResult {
    data object Complete : GattOperationResult
    data object NotQueued : GattOperationResult
    data class Mtu(val value: Int, val successful: Boolean) : GattOperationResult
    data class Read(val value: ByteArray) : GattOperationResult
}

internal data class GattOperationKey(
    val generation: Long,
    val gatt: Any,
    val kind: GattOperationKind,
    val target: Any? = null,
)

internal class GattOperationCoordinator {
    private val operationMutex = Mutex()
    private val stateLock = Any()
    private var pending: Pending? = null

    suspend fun execute(
        key: GattOperationKey,
        label: String,
        timeoutMillis: Long,
        enqueue: () -> Boolean,
        quarantine: () -> Unit,
    ): GattOperationResult = operationMutex.withLock {
        val deferred = CompletableDeferred<GattOperationResult>()
        val operation = Pending(key, deferred)
        synchronized(stateLock) {
            if (pending != null) {
                throw LinkException.Internal("a GATT operation is already pending")
            }
            pending = operation
        }
        var enqueued = false
        try {
            enqueued = enqueue()
            if (!enqueued) return@withLock GattOperationResult.NotQueued
            withTimeout(timeoutMillis) { deferred.await() }
        } catch (error: TimeoutCancellationException) {
            clear(operation)
            if (enqueued) quarantine()
            throw LinkException.TransportTimeout(
                LinkTransportTimeoutKind.GATT_COMMAND,
                "$label timed out; connection closed",
                error,
            )
        } catch (error: CancellationException) {
            clear(operation)
            if (enqueued) quarantine()
            throw error
        } finally {
            clear(operation)
        }
    }

    fun complete(key: GattOperationKey, result: GattOperationResult): Boolean {
        val operation = takeMatching(key) ?: return false
        operation.deferred.complete(result)
        return true
    }

    fun fail(key: GattOperationKey, error: Throwable): Boolean {
        val operation = takeMatching(key) ?: return false
        operation.deferred.completeExceptionally(error)
        return true
    }

    fun failGeneration(generation: Long, gatt: Any, error: Throwable) {
        val operation = synchronized(stateLock) {
            pending?.takeIf {
                it.key.generation == generation && it.key.gatt === gatt
            }?.also { pending = null }
        }
        operation?.deferred?.completeExceptionally(error)
    }

    private fun takeMatching(key: GattOperationKey): Pending? = synchronized(stateLock) {
        pending?.takeIf { it.key.matches(key) }?.also { pending = null }
    }

    private fun clear(operation: Pending) {
        synchronized(stateLock) {
            if (pending === operation) pending = null
        }
    }

    private fun GattOperationKey.matches(other: GattOperationKey): Boolean =
        generation == other.generation &&
            gatt === other.gatt &&
            kind == other.kind &&
            target === other.target

    private class Pending(
        val key: GattOperationKey,
        val deferred: CompletableDeferred<GattOperationResult>,
    )
}
