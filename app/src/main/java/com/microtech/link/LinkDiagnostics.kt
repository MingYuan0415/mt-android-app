package com.microtech.link

import com.microtech.link.storage.BindingJournalState

enum class LinkDiagnosticOperation {
    INITIALIZE,
    BIND,
    RECOVER,
    REFRESH,
    CANCEL,
    HOST_LOSS,
    CLEAR,
}

enum class LinkDiagnosticStage {
    PERSISTENCE,
    CONNECT,
    SECURITY_BOOTSTRAP,
    CAPABILITIES,
    AUTHORIZE_PREPARE,
    CONFIRMATION,
    AUTHORIZE_COMMIT,
    AUTHORIZATION_RECOVERY,
    SNAPSHOT,
    RECONCILE,
}

enum class LinkDiagnosticReason {
    TRANSPORT,
    GATT_PROFILE,
    GATT_SECURITY,
    BOND_REPLACEMENT_REQUIRED,
    AUTHENTICATION,
    MALFORMED_WIRE,
    CONTRACT_MISMATCH,
    REMOTE_ERROR,
    CONFIRMATION_TIMEOUT,
    RECOVERY_PENDING,
    STATE_CONFLICT,
    JOURNAL_CORRUPT,
    PERSISTENCE_FAILURE,
    CREDENTIAL_FAILURE,
    INTERRUPTED,
    INTERNAL,
}

enum class LinkDiagnosticCheck {
    JOURNAL_LOAD,
    JOURNAL_SAVE,
    JOURNAL_CLEAR,
    CREDENTIAL_WRAP,
    CREDENTIAL_UNWRAP,
    PUBLIC_STATE_WIRE,
    PUBLIC_STATE_BOOT_ID,
    PUBLIC_STATE_PROTOCOL_VERSION,
    PUBLIC_STATE_PROFILE_VERSION,
    PUBLIC_STATE_BINDABLE,
    ACTIVE_BINDING,
    RECOVERY_CANDIDATES,
    RECOVERY_TIMEOUT,
    GATT_COMMAND_TIMEOUT,
    RESPONSE_START_TIMEOUT,
    REASSEMBLY_IDLE_TIMEOUT,
    ENVELOPE_PROTOBUF,
    ENVELOPE_CANONICAL,
    ENVELOPE_BOOT_ID,
    ENVELOPE_BODY,
    ENVELOPE_REQUEST_ID,
    CAPABILITIES_RESPONSE,
    CAPABILITIES_FIELDS,
    PREPARE_RESPONSE,
    PREPARE_FIELDS,
    COMMIT_RESPONSE,
    COMMIT_AUTHORIZATION_STATE,
    COMMIT_CREDENTIAL_ID_SHAPE,
    COMMIT_CREDENTIAL_ID_MATCH,
    COMMIT_AUTHORIZATION_ID,
    COMMIT_REMOTE_ERROR,
    RECOVERY_RESPONSE,
    RECOVERY_AUTHORIZATION_STATE,
    RECOVERY_CREDENTIAL_ID_SHAPE,
    RECOVERY_AUTHORIZATION_ID,
    RECOVERY_REMOTE_ERROR,
    SNAPSHOT_REMOTE_ERROR,
    SNAPSHOT_BODY,
    SNAPSHOT_EVENT_SEQUENCE_ZERO,
    SNAPSHOT_EVENT_SEQUENCE_REGRESSED,
    SNAPSHOT_BOOT_ID,
    SNAPSHOT_BINDING_STATE,
    SNAPSHOT_AUTHORIZATION_STATE,
    SNAPSHOT_ENCRYPTED,
    SNAPSHOT_SC_BOND_VERIFIED,
    SNAPSHOT_IDENTITY_KNOWN,
}

enum class LinkDiagnosticJournalState {
    NONE,
    PREPARED,
    COMMIT_UNKNOWN,
    COMMITTED,
    RECOVERY_BLOCKED,
    UNAVAILABLE,
}

data class LinkDiagnosticEvent(
    val operation: LinkDiagnosticOperation,
    val stage: LinkDiagnosticStage,
    val domain: LinkErrorDomain,
    val reason: LinkDiagnosticReason,
    val check: LinkDiagnosticCheck? = null,
    val journalState: LinkDiagnosticJournalState,
)

fun interface LinkDiagnosticSink {
    fun report(event: LinkDiagnosticEvent)

    companion object {
        val NONE = LinkDiagnosticSink { }
    }
}

internal fun LinkDiagnosticEvent.toLogMessage(): String = buildString {
    append("operation_failure operation=")
    append(operation.name.lowercase())
    append(" stage=")
    append(stage.name.lowercase())
    append(" domain=")
    append(domain.name.lowercase())
    append(" reason=")
    append(reason.name.lowercase())
    check?.let {
        append(" check=")
        append(it.name.lowercase())
    }
    append(" journal=")
    append(journalState.name.lowercase())
}

internal fun BindingJournalState?.toDiagnosticState(): LinkDiagnosticJournalState = when (this) {
    BindingJournalState.NONE, null -> LinkDiagnosticJournalState.NONE
    BindingJournalState.PREPARED -> LinkDiagnosticJournalState.PREPARED
    BindingJournalState.COMMIT_UNKNOWN -> LinkDiagnosticJournalState.COMMIT_UNKNOWN
    BindingJournalState.COMMITTED -> LinkDiagnosticJournalState.COMMITTED
    BindingJournalState.RECOVERY_BLOCKED -> LinkDiagnosticJournalState.RECOVERY_BLOCKED
}
