package com.microtech.link.storage

import com.microtech.link.LinkConstants
import java.io.ByteArrayOutputStream

object JournalCodec {
    private const val MAGIC = "MTBJ"
    private const val VERSION = 1
    private const val MIN_BYTES = 4 + 1 + 1 + 8 + 8 + 2 + 2 + 2 + 8 + 8

    fun encode(journal: BindingJournal): ByteArray {
        validate(journal)
        val output = ByteArrayOutputStream()
        output.write(MAGIC.toByteArray(Charsets.US_ASCII))
        output.write(VERSION)
        output.write(journal.state.persistedCode)
        writeU64(output, journal.bootId)
        writeU64(output, journal.authorizationTxnId)
        writeBytes(output, journal.credentialId)
        writeBytes(output, journal.wrappedCredential)
        writeBytes(output, journal.deviceAuthorizationId)
        writeU64(output, journal.expiresAtMillis ?: 0L)
        writeU64(output, journal.updatedAtMillis)
        return output.toByteArray()
    }

    fun decode(encoded: ByteArray): BindingJournal {
        require(encoded.size >= MIN_BYTES) { "journal is truncated" }
        require(encoded.copyOfRange(0, 4).contentEquals(MAGIC.toByteArray(Charsets.US_ASCII))) {
            "journal magic mismatch"
        }
        require(encoded[4].toInt() == VERSION) { "journal version is unsupported" }
        var offset = 5
        val stateCode = encoded[offset++].toInt() and 0xff
        val state = requireNotNull(BindingJournalState.fromPersistedCode(stateCode)) {
            "journal state is invalid"
        }
        val bootId = readU64(encoded, offset)
        offset += 8
        val authorizationTxnId = readU64(encoded, offset)
        offset += 8
        val credentialId = readBytes(encoded, offset)
        offset += 2 + credentialId.size
        val wrappedCredential = readBytes(encoded, offset)
        offset += 2 + wrappedCredential.size
        val deviceAuthorizationId = readBytes(encoded, offset)
        offset += 2 + deviceAuthorizationId.size
        val expiresAtMillis = readU64(encoded, offset)
        offset += 8
        val updatedAtMillis = readU64(encoded, offset)
        offset += 8
        require(offset == encoded.size) { "journal has trailing bytes" }
        val journal = BindingJournal(
            state = state,
            bootId = bootId,
            authorizationTxnId = authorizationTxnId,
            credentialId = credentialId,
            wrappedCredential = wrappedCredential,
            deviceAuthorizationId = deviceAuthorizationId.takeIf { it.isNotEmpty() },
            expiresAtMillis = expiresAtMillis.takeIf { it != 0L },
            updatedAtMillis = updatedAtMillis,
        )
        validate(journal)
        return journal
    }

    private fun writeBytes(output: ByteArrayOutputStream, value: ByteArray?) {
        val bytes = value ?: ByteArray(0)
        require(bytes.size <= 0xffff) { "journal field exceeds 16-bit length" }
        output.write(bytes.size and 0xff)
        output.write((bytes.size shr 8) and 0xff)
        output.write(bytes)
    }

    private fun readBytes(encoded: ByteArray, offset: Int): ByteArray {
        require(offset + 2 <= encoded.size) { "journal is truncated" }
        val length = (encoded[offset].toInt() and 0xff) or
            ((encoded[offset + 1].toInt() and 0xff) shl 8)
        require(offset + 2 + length <= encoded.size) { "journal field is truncated" }
        return encoded.copyOfRange(offset + 2, offset + 2 + length)
    }

    private fun writeU64(output: ByteArrayOutputStream, value: Long) {
        for (shift in 0 until 64 step 8) {
            output.write(((value shr shift) and 0xff).toInt())
        }
    }

    private fun readU64(encoded: ByteArray, offset: Int): Long {
        require(offset + 8 <= encoded.size) { "journal is truncated" }
        var value = 0L
        for (shift in 0 until 64 step 8) {
            value = value or ((encoded[offset + shift / 8].toLong() and 0xff) shl shift)
        }
        return value
    }

    private fun validate(journal: BindingJournal) {
        require(journal.updatedAtMillis in 0 until Long.MAX_VALUE) {
            "journal revision is invalid"
        }
        when (journal.state) {
            BindingJournalState.NONE -> require(
                journal.bootId == 0L &&
                    journal.authorizationTxnId == 0L &&
                    journal.credentialId.isEmpty() &&
                    journal.wrappedCredential.isEmpty() &&
                    journal.deviceAuthorizationId == null &&
                    journal.expiresAtMillis == null,
            ) { "empty journal contains binding data" }
            BindingJournalState.PREPARED,
            BindingJournalState.COMMIT_UNKNOWN,
            BindingJournalState.RECOVERY_BLOCKED,
            -> {
                requireUsableCredential(journal)
                require(journal.deviceAuthorizationId == null) {
                    "pending journal contains a committed authorization id"
                }
                require(journal.expiresAtMillis != null && journal.expiresAtMillis > 0) {
                    "pending journal has no expiration"
                }
            }
            BindingJournalState.COMMITTED -> {
                requireUsableCredential(journal)
                val deviceAuthorizationId = journal.deviceAuthorizationId
                require(deviceAuthorizationId != null &&
                    deviceAuthorizationId.size == 16 &&
                    deviceAuthorizationId.any { it != 0.toByte() }
                ) { "committed journal has an invalid authorization id" }
                require(journal.expiresAtMillis == null) {
                    "committed journal must not expire"
                }
            }
        }
    }

    private fun requireUsableCredential(journal: BindingJournal) {
        require(journal.bootId != 0L && journal.authorizationTxnId != 0L) {
            "journal identity is invalid"
        }
        require(journal.credentialId.isUsableCredential()) { "journal credential id is invalid" }
        require(journal.wrappedCredential.isNotEmpty()) { "journal credential is empty" }
    }

    private fun ByteArray.isUsableCredential(): Boolean =
        size == 16 && any { it != 0.toByte() }
}
