package com.microtech.link

enum class LinkTransportTimeoutKind {
    GATT_COMMAND,
    RESPONSE_START,
    REASSEMBLY_IDLE,
}

sealed class LinkException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class InvalidQr(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class InvalidAdvertisement(message: String, cause: Throwable? = null) :
        LinkException(message, cause)
    class InvalidFrame(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class InvalidWire(message: String, cause: Throwable? = null) : LinkException(message, cause)
    /** Structurally invalid domain credentials (e.g. OPEN with a password);
     * surfaces as the device-side `INVALID_ARGUMENT` status. */
    class InvalidCredentials(message: String, cause: Throwable? = null) : LinkException(message, cause)
    open class Protocol(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class GattProfile(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class GattSecurity(
        val status: Int,
        message: String,
        cause: Throwable? = null,
    ) : LinkException(message, cause)
    class BondReplacementRequired(message: String) : LinkException(message)
    class Authentication(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class SessionExhausted(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class TransportTimeout(
        val kind: LinkTransportTimeoutKind,
        message: String,
        cause: Throwable? = null,
    ) : LinkException(message, cause)
    class NoRecoveryCandidate(message: String, cause: Throwable? = null) :
        LinkException(message, cause)
    class Internal(message: String, cause: Throwable? = null) : LinkException(message, cause)
}
