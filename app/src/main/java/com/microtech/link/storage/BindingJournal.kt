package com.microtech.link.storage

import com.microtech.link.LinkConstants

enum class BindingJournalState(val persistedCode: Int) {
    NONE(0),
    PREPARED(1),
    COMMIT_UNKNOWN(2),
    COMMITTED(3),
    RECOVERY_BLOCKED(4),
    ;

    companion object {
        fun fromPersistedCode(code: Int): BindingJournalState? = entries.firstOrNull {
            it.persistedCode == code
        }
    }
}

class BindingJournal internal constructor(
    val state: BindingJournalState,
    val bootId: Long,
    val authorizationTxnId: Long,
    credentialId: ByteArray,
    wrappedCredential: ByteArray,
    deviceAuthorizationId: ByteArray?,
    val expiresAtMillis: Long?,
    val updatedAtMillis: Long,
) {
    private val credentialIdBytes = credentialId.copyOf()
    private val wrappedCredentialBytes = wrappedCredential.copyOf()
    private val deviceAuthorizationIdBytes = deviceAuthorizationId?.copyOf()

    val credentialId: ByteArray
        get() = credentialIdBytes.copyOf()

    val wrappedCredential: ByteArray
        get() = wrappedCredentialBytes.copyOf()

    val deviceAuthorizationId: ByteArray?
        get() = deviceAuthorizationIdBytes?.copyOf()

    fun prepare(
        bootId: Long,
        authorizationTxnId: Long,
        credentialId: ByteArray,
        wrappedCredential: ByteArray,
        expiresAtMillis: Long,
        nowMillis: Long,
    ): BindingJournal = transition {
        check(state == BindingJournalState.NONE) { "prepare requires state NONE" }
        require(nowMillis < expiresAtMillis) { "prepare must expire in the future" }
        require(bootId != 0L) { "boot id must be nonzero" }
        require(authorizationTxnId != 0L) { "authorization transaction id must be nonzero" }
        require(credentialId.size == LinkConstants.QR_POP_BYTES &&
            credentialId.any { it != 0.toByte() }
        ) { "credential id must be 16 bytes and nonzero" }
        require(wrappedCredential.isNotEmpty()) { "wrapped credential must not be empty" }
        newInstance(
            state = BindingJournalState.PREPARED,
            bootId = bootId,
            authorizationTxnId = authorizationTxnId,
            credentialId = credentialId,
            wrappedCredential = wrappedCredential,
            deviceAuthorizationId = null,
            expiresAtMillis = expiresAtMillis,
            updatedAtMillis = nextRevision(nowMillis),
        )
    }

    fun markCommitInFlight(nowMillis: Long): BindingJournal = transition {
        check(state == BindingJournalState.PREPARED) { "commit in flight requires PREPARED" }
        newInstance(
            state = BindingJournalState.COMMIT_UNKNOWN,
            updatedAtMillis = nextRevision(nowMillis),
        )
    }

    fun markConfirmationRequired(nowMillis: Long): BindingJournal = transition {
        check(state == BindingJournalState.COMMIT_UNKNOWN) {
            "confirmation retry requires COMMIT_UNKNOWN"
        }
        newInstance(
            state = BindingJournalState.PREPARED,
            updatedAtMillis = nextRevision(nowMillis),
        )
    }

    fun markCommitted(
        deviceAuthorizationId: ByteArray,
        nowMillis: Long,
    ): BindingJournal = transition {
        check(state == BindingJournalState.COMMIT_UNKNOWN) {
            "commit success requires COMMIT_UNKNOWN"
        }
        /* The contract fixes device_authorization_id as required, nonzero,
         * exactly 16 bytes; a committed journal outside those bounds would
         * poison every later recovery query. */
        require(deviceAuthorizationId.size == LinkConstants.QR_POP_BYTES &&
            deviceAuthorizationId.any { it != 0.toByte() }
        ) { "device authorization id must be 16 bytes and nonzero" }
        newInstance(
            state = BindingJournalState.COMMITTED,
            deviceAuthorizationId = deviceAuthorizationId,
            expiresAtMillis = null,
            updatedAtMillis = nextRevision(nowMillis),
        )
    }

    fun markAborted(nowMillis: Long): BindingJournal = transition {
        check(state == BindingJournalState.PREPARED ||
            state == BindingJournalState.COMMIT_UNKNOWN
        ) { "abort requires PREPARED or COMMIT_UNKNOWN" }
        cleared(nowMillis)
    }

    fun markRecoveryBlocked(nowMillis: Long): BindingJournal = transition {
        check(state == BindingJournalState.COMMIT_UNKNOWN) {
            "recovery blocked requires COMMIT_UNKNOWN"
        }
        newInstance(
            state = BindingJournalState.RECOVERY_BLOCKED,
            updatedAtMillis = nextRevision(nowMillis),
        )
    }

    fun clear(nowMillis: Long): BindingJournal = transition {
        check(state != BindingJournalState.NONE) { "clear requires a persisted state" }
        cleared(nowMillis)
    }

    fun onDeviceBootChanged(newBootId: Long, nowMillis: Long): BindingJournal = transition {
        require(newBootId != 0L) { "boot id must be nonzero" }
        if (state == BindingJournalState.PREPARED) {
            cleared(nowMillis)
        } else {
            newInstance(
                bootId = newBootId,
                updatedAtMillis = nextRevision(nowMillis),
            )
        }
    }

    fun copyOf(): BindingJournal = BindingJournal(
        state = state,
        bootId = bootId,
        authorizationTxnId = authorizationTxnId,
        credentialId = credentialIdBytes,
        wrappedCredential = wrappedCredentialBytes,
        deviceAuthorizationId = deviceAuthorizationIdBytes,
        expiresAtMillis = expiresAtMillis,
        updatedAtMillis = updatedAtMillis,
    )

    private fun transition(block: BindingJournal.() -> BindingJournal): BindingJournal {
        val result = block()
        check(result !== this) { "transition must produce a new journal" }
        return result
    }

    private fun cleared(nowMillis: Long): BindingJournal = newInstance(
        state = BindingJournalState.NONE,
        bootId = 0L,
        authorizationTxnId = 0L,
        credentialId = ByteArray(0),
        wrappedCredential = ByteArray(0),
        deviceAuthorizationId = null,
        expiresAtMillis = null,
        updatedAtMillis = nextRevision(nowMillis),
    )

    private fun nextRevision(nowMillis: Long): Long {
        require(nowMillis >= 0L) { "journal time must not be negative" }
        check(updatedAtMillis != Long.MAX_VALUE) { "journal revision is exhausted" }
        return maxOf(nowMillis, updatedAtMillis + 1L)
    }

    private fun newInstance(
        state: BindingJournalState = this.state,
        bootId: Long = this.bootId,
        authorizationTxnId: Long = this.authorizationTxnId,
        credentialId: ByteArray = this.credentialIdBytes,
        wrappedCredential: ByteArray = this.wrappedCredentialBytes,
        deviceAuthorizationId: ByteArray? = this.deviceAuthorizationIdBytes,
        expiresAtMillis: Long? = this.expiresAtMillis,
        updatedAtMillis: Long = this.updatedAtMillis,
    ): BindingJournal = BindingJournal(
        state,
        bootId,
        authorizationTxnId,
        credentialId,
        wrappedCredential,
        deviceAuthorizationId,
        expiresAtMillis,
        updatedAtMillis,
    )

    companion object {
        val NONE: BindingJournal = BindingJournal(
            state = BindingJournalState.NONE,
            bootId = 0L,
            authorizationTxnId = 0L,
            credentialId = ByteArray(0),
            wrappedCredential = ByteArray(0),
            deviceAuthorizationId = null,
            expiresAtMillis = null,
            updatedAtMillis = 0L,
        )
    }
}
