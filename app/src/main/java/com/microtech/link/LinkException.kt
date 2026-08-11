package com.microtech.link

sealed class LinkException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class InvalidQr(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class InvalidAdvertisement(message: String, cause: Throwable? = null) :
        LinkException(message, cause)
    class InvalidFrame(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class InvalidWire(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class Protocol(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class GattProfile(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class GattSecurity(
        val status: Int,
        message: String,
        cause: Throwable? = null,
    ) : LinkException(message, cause)
    class BondReplacementRequired(message: String) : LinkException(message)
    class Authentication(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class SessionExhausted(message: String, cause: Throwable? = null) : LinkException(message, cause)
    class NoRecoveryCandidate(message: String, cause: Throwable? = null) :
        LinkException(message, cause)
    class Internal(message: String, cause: Throwable? = null) : LinkException(message, cause)
}
