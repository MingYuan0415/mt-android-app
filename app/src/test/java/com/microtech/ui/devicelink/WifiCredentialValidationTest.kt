package com.microtech.ui.devicelink

import com.microtech.link.v1.WifiSecurity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiCredentialValidationTest {
    @Test
    fun acceptsValidPersonalCredentials() {
        assertTrue(validateWifiCredentials("Home", "password", WifiSecurity.PERSONAL).valid)
    }

    @Test
    fun rejectsSsidByteLimitAndControls() {
        assertFalse(validateWifiCredentials("中".repeat(11), "password", WifiSecurity.PERSONAL).valid)
        assertFalse(validateWifiCredentials("Home\n", "password", WifiSecurity.PERSONAL).valid)
    }

    @Test
    fun validatesPersonalPasswordAndOpenNetwork() {
        assertFalse(validateWifiCredentials("Home", "short", WifiSecurity.PERSONAL).valid)
        assertFalse(validateWifiCredentials("Home", "pass\u0001word", WifiSecurity.PERSONAL).valid)
        assertTrue(validateWifiCredentials("Guest", "", WifiSecurity.OPEN).valid)
        assertFalse(validateWifiCredentials("Guest", "unexpected", WifiSecurity.OPEN).valid)
    }
}
