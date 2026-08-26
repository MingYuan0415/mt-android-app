package com.microtech.link.v1

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class V1PairingPhase {
    IDLE,
    OPENING_WINDOW,
    WAITING_FOR_SYSTEM_PAIRING,
    VERIFYING_PASSKEY,
    AUTHENTICATED,
    FAILED,
}

data class V1PairingState(
    val phase: V1PairingPhase = V1PairingPhase.IDLE,
    val passkey: Int? = null,
    val error: String? = null,
)

/** UI-facing state only; Android's system pairing flow owns the link keys. */
class V1PairingStateMachine {
    private val mutableState = MutableStateFlow(V1PairingState())
    val state: StateFlow<V1PairingState> = mutableState.asStateFlow()

    fun begin() {
        mutableState.value = V1PairingState(V1PairingPhase.OPENING_WINDOW)
    }

    fun systemPairingStarted() {
        mutableState.value = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_PAIRING)
    }

    fun passkeyShown(passkey: Int) {
        require(passkey in 0..999_999) { "passkey must contain six decimal digits" }
        mutableState.value = V1PairingState(
            phase = V1PairingPhase.VERIFYING_PASSKEY,
            passkey = passkey,
        )
    }

    fun authenticated() {
        mutableState.value = V1PairingState(V1PairingPhase.AUTHENTICATED)
    }

    fun failed(message: String) {
        mutableState.value = V1PairingState(
            phase = V1PairingPhase.FAILED,
            error = message.ifBlank { "Pairing failed" },
        )
    }

    fun reset() {
        mutableState.value = V1PairingState()
    }
}