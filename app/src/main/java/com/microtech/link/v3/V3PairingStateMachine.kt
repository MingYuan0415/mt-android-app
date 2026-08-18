package com.microtech.link.v3

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class V3PairingPhase {
    IDLE,
    OPENING_WINDOW,
    WAITING_FOR_SYSTEM_PAIRING,
    VERIFYING_PASSKEY,
    AUTHENTICATED,
    FAILED,
}

data class V3PairingState(
    val phase: V3PairingPhase = V3PairingPhase.IDLE,
    val passkey: Int? = null,
    val error: String? = null,
)

/** UI-facing state only; Android's system pairing flow owns the link keys. */
class V3PairingStateMachine {
    private val mutableState = MutableStateFlow(V3PairingState())
    val state: StateFlow<V3PairingState> = mutableState.asStateFlow()

    fun begin() {
        mutableState.value = V3PairingState(V3PairingPhase.OPENING_WINDOW)
    }

    fun systemPairingStarted() {
        mutableState.value = V3PairingState(V3PairingPhase.WAITING_FOR_SYSTEM_PAIRING)
    }

    fun passkeyShown(passkey: Int) {
        require(passkey in 0..999_999) { "passkey must contain six decimal digits" }
        mutableState.value = V3PairingState(
            phase = V3PairingPhase.VERIFYING_PASSKEY,
            passkey = passkey,
        )
    }

    fun authenticated() {
        mutableState.value = V3PairingState(V3PairingPhase.AUTHENTICATED)
    }

    fun failed(message: String) {
        mutableState.value = V3PairingState(
            phase = V3PairingPhase.FAILED,
            error = message.ifBlank { "Pairing failed" },
        )
    }

    fun reset() {
        mutableState.value = V3PairingState()
    }
}
