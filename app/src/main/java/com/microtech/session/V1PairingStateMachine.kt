package com.microtech.session

import com.microtech.link.v1.V1PairingFailureReason
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class V1PairingPhase {
    IDLE,
    OPENING_WINDOW,
    WAITING_FOR_SYSTEM_CONFIRMATION,
    AUTHENTICATED,
    FAILED,
}

data class V1PairingState(
    val phase: V1PairingPhase = V1PairingPhase.IDLE,
    val failureReason: V1PairingFailureReason? = null,
    val error: String? = null,
    val retainService: Boolean = phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
    val authorizationId: String? = null,
)

/** UI-facing Numeric Comparison state; Android and the device complete confirmation. */
class V1PairingStateMachine {
    private val mutableState = MutableStateFlow(V1PairingState())
    val state: StateFlow<V1PairingState> = mutableState.asStateFlow()

    fun begin() {
        mutableState.value = V1PairingState(V1PairingPhase.OPENING_WINDOW)
    }

    fun systemPairingStarted() {
        mutableState.value = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION)
    }

    fun authenticated(retainUntilSync: Boolean = false) {
        mutableState.value = V1PairingState(
            V1PairingPhase.AUTHENTICATED,
            retainService = retainUntilSync,
            authorizationId = mutableState.value.authorizationId ?: UUID.randomUUID().toString(),
        )
    }

    fun failed(reason: V1PairingFailureReason, message: String) {
        mutableState.value = V1PairingState(
            phase = V1PairingPhase.FAILED,
            failureReason = reason,
            error = message.ifBlank { "配对失败" },
        )
    }

    fun reset() {
        mutableState.value = V1PairingState()
    }
}
