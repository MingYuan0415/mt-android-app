package com.microtech.link.ble

import com.microtech.link.LinkConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GattProfilePolicyTest {
    @Test
    fun existingBondRequiresResetOnlyForABoundReplacementWindow() {
        val replacementFlags = LinkConstants.PUBLIC_LINK_FLAG_BOUND or
            LinkConstants.PUBLIC_LINK_FLAG_BINDABLE

        assertEquals(true, requiresBondResetBeforeBootstrap(true, true, replacementFlags))
        assertEquals(false, requiresBondResetBeforeBootstrap(false, true, replacementFlags))
        assertEquals(false, requiresBondResetBeforeBootstrap(true, false, replacementFlags))
        assertEquals(
            false,
            requiresBondResetBeforeBootstrap(
                true,
                true,
                LinkConstants.PUBLIC_LINK_FLAG_BINDABLE,
            ),
        )
    }

    @Test
    fun completeV1ProfileHasNoBindingViolationOrAdvisory() {
        val assessment = assessGattProfile(
            hasDeviceLinkService = true,
            linkStateProperties = PROPERTY_READ or PROPERTY_NOTIFY,
            sessionRxProperties = PROPERTY_WRITE,
            sessionTxProperties = PROPERTY_INDICATE,
            controlRxProperties = PROPERTY_WRITE,
            controlTxProperties = PROPERTY_INDICATE or PROPERTY_NOTIFY,
            hasTransferService = true,
            transferRxProperties = PROPERTY_WRITE_NO_RESPONSE,
            transferTxProperties = PROPERTY_NOTIFY,
            transferStateProperties = PROPERTY_READ or PROPERTY_NOTIFY,
        )

        assertNull(assessment.requiredViolation)
        assertEquals(emptyList<String>(), assessment.advisoryCodes)
    }

    @Test
    fun bindingMinimumAcceptsMissingControlAndTransferWithAdvisories() {
        val assessment = assessGattProfile(
            hasDeviceLinkService = true,
            linkStateProperties = PROPERTY_READ,
            sessionRxProperties = PROPERTY_WRITE,
            sessionTxProperties = PROPERTY_INDICATE,
            controlRxProperties = null,
            controlTxProperties = null,
            hasTransferService = false,
            transferRxProperties = null,
            transferTxProperties = null,
            transferStateProperties = null,
        )

        assertNull(assessment.requiredViolation)
        assertEquals(
            listOf(
                "gatt_link_state_notify_missing",
                "gatt_control_rx_missing",
                "gatt_control_tx_missing",
                "gatt_transfer_service_missing",
            ),
            assessment.advisoryCodes,
        )
    }

    @Test
    fun malformedOptionalProfileDoesNotBlockBinding() {
        val assessment = assessGattProfile(
            hasDeviceLinkService = true,
            linkStateProperties = PROPERTY_READ or PROPERTY_NOTIFY,
            sessionRxProperties = PROPERTY_WRITE,
            sessionTxProperties = PROPERTY_INDICATE,
            controlRxProperties = PROPERTY_READ,
            controlTxProperties = PROPERTY_READ,
            hasTransferService = true,
            transferRxProperties = PROPERTY_WRITE,
            transferTxProperties = PROPERTY_INDICATE,
            transferStateProperties = PROPERTY_READ,
        )

        assertNull(assessment.requiredViolation)
        assertEquals(
            listOf(
                "gatt_control_rx_write_missing",
                "gatt_control_tx_indicate_missing",
                "gatt_control_tx_notify_missing",
                "gatt_transfer_rx_write_without_response_missing",
                "gatt_transfer_tx_notify_missing",
                "gatt_transfer_state_read_notify_missing",
            ),
            assessment.advisoryCodes,
        )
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
    ) {
        fun assess(): GattProfileAssessment = assessGattProfile(
            hasDeviceLinkService = hasDeviceLinkService,
            linkStateProperties = linkStateProperties,
            sessionRxProperties = sessionRxProperties,
            sessionTxProperties = sessionTxProperties,
            controlRxProperties = null,
            controlTxProperties = null,
            hasTransferService = false,
            transferRxProperties = null,
            transferTxProperties = null,
            transferStateProperties = null,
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
