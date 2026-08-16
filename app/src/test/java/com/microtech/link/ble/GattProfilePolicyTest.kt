package com.microtech.link.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GattProfilePolicyTest {
    @Test
    fun everyExistingBondRequiresResetBeforeQrBootstrap() {
        assertEquals(true, requiresBondResetBeforeBootstrap(true, true))
        assertEquals(false, requiresBondResetBeforeBootstrap(false, true))
        assertEquals(false, requiresBondResetBeforeBootstrap(true, false))
    }

    @Test
    fun completeV2ProfileHasNoBindingViolationOrAdvisory() {
        val assessment = assessGattProfile(
            hasDeviceLinkService = true,
            linkStateProperties = PROPERTY_READ or PROPERTY_NOTIFY,
            sessionRxProperties = PROPERTY_WRITE,
            sessionTxProperties = PROPERTY_INDICATE,
            controlRxProperties = PROPERTY_WRITE,
            controlTxProperties = PROPERTY_INDICATE,
        )

        assertNull(assessment.requiredViolation)
        assertEquals(emptyList<String>(), assessment.advisoryCodes)
    }

    @Test
    fun missingControlEndpointsBlockBinding() {
        val assessment = assessGattProfile(
            hasDeviceLinkService = true,
            linkStateProperties = PROPERTY_READ,
            sessionRxProperties = PROPERTY_WRITE,
            sessionTxProperties = PROPERTY_INDICATE,
            controlRxProperties = null,
            controlTxProperties = null,
        )

        assertEquals("control RX endpoint is unavailable", assessment.requiredViolation)
    }

    @Test
    fun malformedControlProfileBlocksBinding() {
        val assessment = assessGattProfile(
            hasDeviceLinkService = true,
            linkStateProperties = PROPERTY_READ or PROPERTY_NOTIFY,
            sessionRxProperties = PROPERTY_WRITE,
            sessionTxProperties = PROPERTY_INDICATE,
            controlRxProperties = PROPERTY_READ,
            controlTxProperties = PROPERTY_READ,
        )

        assertEquals("control RX must be writable", assessment.requiredViolation)
    }

    @Test
    fun everyBindingEndpointAndPropertyRemainsMandatory() {
        val valid = ProfileShape()
        val cases = listOf(
            valid.copy(hasDeviceLinkService = false) to "Device Link service is unavailable",
            valid.copy(linkStateProperties = null) to "link state endpoint is unavailable",
            valid.copy(linkStateProperties = PROPERTY_NOTIFY) to "link state must be readable",
            valid.copy(sessionRxProperties = null) to "session RX endpoint is unavailable",
            valid.copy(sessionRxProperties = PROPERTY_READ) to "session RX must be writable",
            valid.copy(sessionTxProperties = null) to "session TX endpoint is unavailable",
            valid.copy(sessionTxProperties = PROPERTY_NOTIFY) to
                "session TX must support indications",
            valid.copy(controlRxProperties = null) to "control RX endpoint is unavailable",
            valid.copy(controlRxProperties = PROPERTY_READ) to "control RX must be writable",
            valid.copy(controlTxProperties = null) to "control TX endpoint is unavailable",
            valid.copy(controlTxProperties = PROPERTY_READ) to
                "control TX must support indications",
        )

        cases.forEach { (shape, expected) ->
            assertEquals(expected, shape.assess().requiredViolation)
        }
    }

    private data class ProfileShape(
        val hasDeviceLinkService: Boolean = true,
        val linkStateProperties: Int? = PROPERTY_READ or PROPERTY_NOTIFY,
        val sessionRxProperties: Int? = PROPERTY_WRITE,
        val sessionTxProperties: Int? = PROPERTY_INDICATE,
        val controlRxProperties: Int? = PROPERTY_WRITE,
        val controlTxProperties: Int? = PROPERTY_INDICATE,
    ) {
        fun assess(): GattProfileAssessment = assessGattProfile(
            hasDeviceLinkService = hasDeviceLinkService,
            linkStateProperties = linkStateProperties,
            sessionRxProperties = sessionRxProperties,
            sessionTxProperties = sessionTxProperties,
            controlRxProperties = controlRxProperties,
            controlTxProperties = controlTxProperties,
        )
    }

    private companion object {
        const val PROPERTY_READ = 0x02
        const val PROPERTY_WRITE_NO_RESPONSE = 0x04
        const val PROPERTY_WRITE = 0x08
        const val PROPERTY_NOTIFY = 0x10
        const val PROPERTY_INDICATE = 0x20
    }
}
