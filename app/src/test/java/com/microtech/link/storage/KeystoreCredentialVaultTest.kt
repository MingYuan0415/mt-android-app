package com.microtech.link.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KeystoreCredentialVaultTest {
    @Test
    fun keyStoreInitializationIsDeferredUntilFirstOperation() {
        var loaded = false
        val vault = KeystoreCredentialVault(
            keyStoreLoader = {
                loaded = true
                throw IllegalStateException("keystore unavailable")
            },
        )
        assertFalse(loaded)
        assertThrows(IllegalStateException::class.java) { vault.wrap(ByteArray(4) { 1 }) }
        assertTrue(loaded)
    }

    @Test
    fun truncatedWrappedCredentialIsRejectedBeforeKeyStoreAccess() {
        var loaded = false
        val vault = KeystoreCredentialVault(keyStoreLoader = {
            loaded = true
            throw IllegalStateException("keystore unavailable")
        })
        assertThrows(IllegalArgumentException::class.java) { vault.unwrap(byteArrayOf(1, 2, 3)) }
        assertFalse(loaded)
    }

    @Test
    fun unsupportedWrappedVersionIsRejectedBeforeKeyStoreAccess() {
        var loaded = false
        val vault = KeystoreCredentialVault(keyStoreLoader = {
            loaded = true
            throw IllegalStateException("keystore unavailable")
        })
        assertThrows(IllegalArgumentException::class.java) { vault.unwrap(ByteArray(64)) }
        assertFalse(loaded)
    }
}
