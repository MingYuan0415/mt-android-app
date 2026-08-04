package com.microtech.provisioning

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.math.max

enum class StressSessionPhase {
    CONNECTING,
    RUNNING,
    PAUSED_AFTER_FAILURE,
    WAITING_CLEANUP,
    COMPLETED,
    FAILED,
    ABORTED,
}

enum class StressFailureCode {
    REQUEST_TIMEOUT,
    REQUEST_FAILED,
    MAXIMUM_IDLE_EXCEEDED,
    TRANSPORT_DISCONNECTED,
    APP_BACKGROUNDED,
    BLUETOOTH_PERMISSION,
    BLUETOOTH_DISABLED,
    SECURITY_AUTHENTICATION,
    DEVICE_NOT_FOUND,
    UNSUPPORTED_PROTOCOL,
}

data class StressSessionState(
    val phase: StressSessionPhase = StressSessionPhase.CONNECTING,
    val elapsedMs: Long = 0,
    val successfulRequests: Long = 0,
    val lastLatencyMs: Long? = null,
    val averageLatencyMs: Long? = null,
    val maximumLatencyMs: Long? = null,
    val lastSuccessAgeMs: Long = 0,
    val maximumSuccessGapMs: Long = 0,
    val hadFailure: Boolean = false,
    val failure: StressFailureCode? = null,
)

class StressSessionController(
    private val client: ProvisioningClient,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val mutableState = MutableStateFlow(StressSessionState())
    val state: StateFlow<StressSessionState> = mutableState.asStateFlow()

    private var cadenceJob: Job? = null
    private var tickerJob: Job? = null
    private var eventJob: Job? = null
    private var measuredStartedAtMs = 0L
    private var lastSuccessAtMs = 0L
    private var nextRequestAtMs = 0L
    private var totalLatencyMs = 0L
    private var closing = false

    suspend fun start(bootstrap: ProvisioningBootstrap) {
        check(mutableState.value.phase == StressSessionPhase.CONNECTING)
        eventJob = scope.launch {
            client.events.collect { event ->
                if (event == ClientEvent.TransportDisconnected) handleTransportDisconnected()
            }
        }
        try {
            client.connect(bootstrap)
        } catch (error: Throwable) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            failTerminal(error.toStressFailure())
            return
        }
        if (mutableState.value.phase != StressSessionPhase.CONNECTING) return

        val now = nowMs()
        measuredStartedAtMs = now
        lastSuccessAtMs = now
        nextRequestAtMs = now + REQUEST_INTERVAL_MS
        mutableState.value = StressSessionState(phase = StressSessionPhase.RUNNING)
        startTicker()
        startCadence()
    }

    fun continueAfterFailure() {
        if (mutableState.value.phase != StressSessionPhase.PAUSED_AFTER_FAILURE) return
        mutableState.update { it.copy(phase = StressSessionPhase.RUNNING, failure = null) }
        nextRequestAtMs = nowMs()
        startCadence()
    }

    fun markCleanupStarted() {
        if (mutableState.value.phase != StressSessionPhase.RUNNING &&
            mutableState.value.phase != StressSessionPhase.PAUSED_AFTER_FAILURE
        ) return
        mutableState.update { it.copy(phase = StressSessionPhase.WAITING_CLEANUP, failure = null) }
        cadenceJob?.cancel()
        cadenceJob = null
    }

    fun abort() {
        if (mutableState.value.phase.isTerminal()) return
        mutableState.update { it.copy(phase = StressSessionPhase.ABORTED) }
        stopJobs()
        closeClient()
    }

    fun failForBackground() = failTerminal(StressFailureCode.APP_BACKGROUNDED)

    fun failForBluetoothPermission() = failTerminal(StressFailureCode.BLUETOOTH_PERMISSION)

    fun failForBluetoothDisabled() = failTerminal(StressFailureCode.BLUETOOTH_DISABLED)

    fun shutdown(closeClient: Boolean = true) {
        stopJobs()
        if (closeClient) closeClient()
    }

    private fun startCadence() {
        cadenceJob?.cancel()
        cadenceJob = scope.launch {
            while (mutableState.value.phase == StressSessionPhase.RUNNING) {
                delay(max(0L, nextRequestAtMs - nowMs()))
                if (mutableState.value.phase != StressSessionPhase.RUNNING) return@launch
                val requestStartedAt = nowMs()
                val remainingIdleMs = MAXIMUM_IDLE_MS - (requestStartedAt - lastSuccessAtMs)
                if (remainingIdleMs <= 0L) {
                    pauseAfterFailure(StressFailureCode.MAXIMUM_IDLE_EXCEEDED)
                    return@launch
                }

                val result = try {
                    withTimeout(remainingIdleMs) { client.getSnapshot() }
                    Result.success(Unit)
                } catch (error: Throwable) {
                    if (error is CancellationException && error !is TimeoutCancellationException) {
                        return@launch
                    }
                    Result.failure(error)
                }
                val completedAt = nowMs()
                if (result.isFailure) {
                    val failure = if (result.exceptionOrNull() is TimeoutCancellationException) {
                        StressFailureCode.REQUEST_TIMEOUT
                    } else {
                        StressFailureCode.REQUEST_FAILED
                    }
                    pauseAfterFailure(failure)
                    return@launch
                }

                val latency = completedAt - requestStartedAt
                val successGap = completedAt - lastSuccessAtMs
                if (successGap > MAXIMUM_IDLE_MS) {
                    pauseAfterFailure(StressFailureCode.MAXIMUM_IDLE_EXCEEDED)
                    return@launch
                }
                lastSuccessAtMs = completedAt
                totalLatencyMs += latency
                mutableState.update { current ->
                    val count = current.successfulRequests + 1
                    current.copy(
                        successfulRequests = count,
                        lastLatencyMs = latency,
                        averageLatencyMs = totalLatencyMs / count,
                        maximumLatencyMs = max(current.maximumLatencyMs ?: 0L, latency),
                        lastSuccessAgeMs = 0,
                        maximumSuccessGapMs = max(current.maximumSuccessGapMs, successGap),
                    )
                }
                val scheduled = nextRequestAtMs + REQUEST_INTERVAL_MS
                nextRequestAtMs = if (scheduled <= completedAt) completedAt else scheduled
            }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (!mutableState.value.phase.isTerminal()) {
                val now = nowMs()
                mutableState.update {
                    it.copy(
                        elapsedMs = max(0L, now - measuredStartedAtMs),
                        lastSuccessAgeMs = max(0L, now - lastSuccessAtMs),
                    )
                }
                delay(TICK_INTERVAL_MS)
            }
        }
    }

    private fun pauseAfterFailure(failure: StressFailureCode) {
        if (mutableState.value.phase != StressSessionPhase.RUNNING) return
        mutableState.update {
            it.copy(
                phase = StressSessionPhase.PAUSED_AFTER_FAILURE,
                hadFailure = true,
                failure = failure,
            )
        }
        cadenceJob = null
    }

    private fun handleTransportDisconnected() {
        when (mutableState.value.phase) {
            StressSessionPhase.WAITING_CLEANUP -> {
                mutableState.update { it.copy(phase = StressSessionPhase.COMPLETED) }
                stopJobs()
                closeClient()
            }
            StressSessionPhase.RUNNING,
            StressSessionPhase.PAUSED_AFTER_FAILURE,
            -> failTerminal(StressFailureCode.TRANSPORT_DISCONNECTED)
            StressSessionPhase.CONNECTING -> failTerminal(StressFailureCode.TRANSPORT_DISCONNECTED)
            else -> Unit
        }
    }

    private fun failTerminal(failure: StressFailureCode) {
        if (mutableState.value.phase.isTerminal()) return
        mutableState.update {
            it.copy(
                phase = StressSessionPhase.FAILED,
                hadFailure = true,
                failure = failure,
            )
        }
        stopJobs()
        closeClient()
    }

    private fun stopJobs() {
        cadenceJob?.cancel()
        tickerJob?.cancel()
        eventJob?.cancel()
        cadenceJob = null
        tickerJob = null
        eventJob = null
    }

    private fun closeClient() {
        if (closing) return
        closing = true
        scope.launch { runCatching { client.closeSession() } }
    }

    private fun Throwable.toStressFailure(): StressFailureCode = when (this) {
        is ProvisioningConnectionException.PermissionDenied -> StressFailureCode.BLUETOOTH_PERMISSION
        is ProvisioningConnectionException.BluetoothDisabled -> StressFailureCode.BLUETOOTH_DISABLED
        is ProvisioningConnectionException.SecurityAuthentication ->
            StressFailureCode.SECURITY_AUTHENTICATION
        is ProvisioningConnectionException.DeviceNotFound -> StressFailureCode.DEVICE_NOT_FOUND
        is ProvisioningCompatibilityException -> StressFailureCode.UNSUPPORTED_PROTOCOL
        is TimeoutCancellationException -> StressFailureCode.REQUEST_TIMEOUT
        else -> StressFailureCode.REQUEST_FAILED
    }

    private fun StressSessionPhase.isTerminal(): Boolean = when (this) {
        StressSessionPhase.COMPLETED,
        StressSessionPhase.FAILED,
        StressSessionPhase.ABORTED,
        -> true
        else -> false
    }

    companion object {
        const val REQUEST_INTERVAL_MS = 2_000L
        const val MAXIMUM_IDLE_MS = 10_000L
        private const val TICK_INTERVAL_MS = 500L
    }
}
