package com.microtech.session

import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1Status
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState

enum class ProvisionStage(val command: Operation? = null) {
    SAVING(Operation.SET_CREDENTIALS),
    DISCONNECTING(Operation.DISCONNECT),
    CONNECTING(Operation.CONNECT),
    CONFIRM_SWITCH, CONNECTED, OTHER_NETWORK, FAILED, INTERRUPTED,
}

/** Only the foreground connection that started this sequence can advance it. */
data class WifiProvision(
    val ssid: String,
    val stage: ProvisionStage,
    val switching: Boolean = false,
    val operationId: Long? = null,
    val failure: WifiFailure = WifiFailure.NONE,
    val rejection: V1Status? = null,
    val security: WifiSecurity = WifiSecurity.PERSONAL,
) {
    val running get() = stage.command != null

    internal fun canSend(wifi: V1WifiStatus?): Boolean {
        if (wifi == null) return false
        val idle = wifi.state == WifiState.IDLE || wifi.state == WifiState.ERROR
        return when (stage) {
            ProvisionStage.SAVING -> idle || (switching && wifi.state == WifiState.CONNECTED)
            ProvisionStage.DISCONNECTING -> switching && wifi.state == WifiState.CONNECTED &&
                wifi.profileSsid.decodeToString() == ssid
            ProvisionStage.CONNECTING -> idle && wifi.profileSsid.decodeToString() == ssid
            else -> false
        }
    }

    internal fun acknowledged(record: V1OperationRecord, wifi: V1WifiStatus?): WifiProvision {
        val matches = wifi?.profileSsid?.decodeToString() == ssid
        val next = when {
            operationId != record.operationId || stage.command != record.operation -> ProvisionStage.INTERRUPTED
            record.phase == OperationPhase.FAILED -> return copy(stage = ProvisionStage.FAILED, failure = record.failure)
            wifi == null || wifi.state == WifiState.UNAVAILABLE -> ProvisionStage.INTERRUPTED
            stage == ProvisionStage.CONNECTING -> when {
                wifi.state != WifiState.CONNECTED || wifi.failure != WifiFailure.NONE -> ProvisionStage.INTERRUPTED
                matches -> ProvisionStage.CONNECTED
                else -> ProvisionStage.OTHER_NETWORK
            }
            !matches -> ProvisionStage.INTERRUPTED
            stage == ProvisionStage.SAVING && wifi.state == WifiState.CONNECTED && switching ->
                ProvisionStage.DISCONNECTING
            wifi.state == WifiState.IDLE || (stage == ProvisionStage.SAVING && wifi.state == WifiState.ERROR) ->
                ProvisionStage.CONNECTING
            else -> ProvisionStage.INTERRUPTED
        }
        return copy(stage = next, operationId = null)
    }
}
