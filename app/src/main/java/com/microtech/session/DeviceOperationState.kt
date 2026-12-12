package com.microtech.session

import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationCompleteResult
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.ScanCompleteResult
import com.microtech.link.v1.V1OperationRecord

enum class DeviceOperationPhase { IDLE, ACTIVE, TERMINAL_PENDING_ACK, RECOVERY_REQUIRED }

/** History belongs to the device. Only the current link can own the live slot. */
internal data class DeviceOperationState(
    val operation: V1OperationRecord? = null,
    val pendingOperationId: Long? = null,
    val recoveryRequired: Boolean = false,
    val lastScan: ScanCompleteResult? = null,
    val lastOperation: OperationCompleteResult? = null,
    val lastScanGeneration: Long = -1L,
    val lastOperationGeneration: Long = -1L,
    val wifiSelection: WifiNetworkSelectionState = WifiNetworkSelectionState(),
) {
    fun clearSlot(): DeviceOperationState = copy(
        operation = null,
        pendingOperationId = null,
        recoveryRequired = false,
        wifiSelection = wifiSelection.interruptScan(),
    )

    fun active(record: V1OperationRecord): DeviceOperationState = copy(
        recoveryRequired = false,
        operation = record,
        pendingOperationId = record.operationId,
        wifiSelection = if (record.operation == Operation.SCAN) {
            wifiSelection.copy(phase = WifiScanPhase.SCANNING, failure = null)
        } else wifiSelection.interruptScan(),
    )

    fun terminal(
        record: V1OperationRecord,
        generation: Long,
        current: Boolean,
        now: Long,
    ): DeviceOperationState {
        val history = when {
            record.operation == Operation.SCAN && generation >= lastScanGeneration -> copy(
                lastScan = ScanCompleteResult(record.operationId, record.failure, record.networks),
                lastScanGeneration = generation,
                wifiSelection = if (current) wifiSelection.completed(record, now) else wifiSelection,
            )
            record.operation != Operation.SCAN && generation >= lastOperationGeneration -> copy(
                lastOperation = OperationCompleteResult(record.operationId, record.operation, record.failure),
                lastOperationGeneration = generation,
            )
            else -> this
        }
        if (!current) return history
        return history.clearSlot().copy(operation = record)
    }
}

private fun WifiNetworkSelectionState.interruptScan() =
    if (phase == WifiScanPhase.SCANNING) copy(phase = WifiScanPhase.INTERRUPTED, failure = null) else this

private fun WifiNetworkSelectionState.completed(record: V1OperationRecord, now: Long): WifiNetworkSelectionState {
    if (record.phase == OperationPhase.FAILED) return copy(phase = WifiScanPhase.FAILED, failure = record.failure)
    val sorted = record.networks.sortedByDescending { it.rssiDbm }
        .distinctBy { it.ssid.decodeToString() to it.security }
    return copy(networks = sorted, phase = WifiScanPhase.COMPLETE, scannedAtMillis = now, failure = null)
}
