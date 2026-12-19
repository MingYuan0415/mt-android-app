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
    fun endConnection(): DeviceOperationState = clearSlot().resetSelection()

    fun resetSelection(): DeviceOperationState = copy(
        wifiSelection = WifiNetworkSelectionState(
            networks = wifiSelection.networks,
            scannedAtMillis = wifiSelection.scannedAtMillis,
        ),
    )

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
        wifiSelection = if (record.operation == Operation.SCAN && pendingOperationId == record.operationId) {
            wifiSelection
        } else wifiSelection.interruptScan(),
    )

    fun terminal(
        record: V1OperationRecord,
        generation: Long,
        current: Boolean,
        now: Long,
    ): DeviceOperationState {
        val localScan = wifiSelection.phase == WifiScanPhase.SCANNING &&
            (pendingOperationId == null || pendingOperationId == record.operationId)
        val history = when {
            record.operation == Operation.SCAN && generation >= lastScanGeneration -> copy(
                lastScan = ScanCompleteResult(record.operationId, record.failure, record.networks),
                lastScanGeneration = generation,
                wifiSelection = when {
                    !current -> wifiSelection
                    localScan -> wifiSelection.completed(record, now)
                    record.phase == OperationPhase.SUCCEEDED && wifiSelection.phase == WifiScanPhase.IDLE ->
                        wifiSelection.copy(networks = record.sortedNetworks())
                    else -> wifiSelection
                },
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

internal fun WifiNetworkSelectionState.interruptScan() =
    if (phase == WifiScanPhase.SCANNING) copy(phase = WifiScanPhase.INTERRUPTED, failure = null) else this

private fun WifiNetworkSelectionState.completed(record: V1OperationRecord, now: Long): WifiNetworkSelectionState {
    if (record.phase == OperationPhase.FAILED) return copy(phase = WifiScanPhase.FAILED, failure = record.failure)
    return copy(networks = record.sortedNetworks(), phase = WifiScanPhase.COMPLETE, scannedAtMillis = now, failure = null)
}

private fun V1OperationRecord.sortedNetworks() = networks.sortedByDescending { it.rssiDbm }
    .distinctBy { it.ssid.decodeToString() to it.security }
