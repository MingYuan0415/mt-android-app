package com.microtech.link.storage

interface CredentialVault {
    fun wrap(plaintext: ByteArray): ByteArray

    fun unwrap(wrapped: ByteArray): ByteArray
}

interface BindingJournalStore {
    suspend fun load(): BindingJournal?

    suspend fun save(journal: BindingJournal)

    suspend fun clear()
}

class BindingJournalCorruptedException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
