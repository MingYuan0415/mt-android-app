package com.microtech.ui.provisioning

import com.microtech.provisioning.ProvisioningCompatibilityException
import com.microtech.provisioning.ProvisioningConnectionException
import com.microtech.provisioning.ProvisioningResponseException
import com.microtech.provisioning.contract.v1.FailureReason
import com.microtech.provisioning.contract.v1.ProvisioningResponse
import com.microtech.provisioning.contract.v1.ResponseCode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeoutException

class ProvisioningUiMapperTest {
    @Test
    fun mapsEveryStableFailureReason() {
        val expected = mapOf(
            FailureReason.FAILURE_REASON_AUTHENTICATION to ProvisioningErrorCode.WIFI_AUTHENTICATION,
            FailureReason.FAILURE_REASON_AP_NOT_FOUND to ProvisioningErrorCode.AP_NOT_FOUND,
            FailureReason.FAILURE_REASON_ASSOCIATION_TIMEOUT to ProvisioningErrorCode.ASSOCIATION_TIMEOUT,
            FailureReason.FAILURE_REASON_DHCP_TIMEOUT to ProvisioningErrorCode.DHCP_TIMEOUT,
            FailureReason.FAILURE_REASON_LINK_LOST to ProvisioningErrorCode.LINK_LOST,
            FailureReason.FAILURE_REASON_RADIO_UNAVAILABLE to ProvisioningErrorCode.RADIO_UNAVAILABLE,
            FailureReason.FAILURE_REASON_STORAGE to ProvisioningErrorCode.STORAGE,
            FailureReason.FAILURE_REASON_CANCELED to ProvisioningErrorCode.CANCELED,
            FailureReason.FAILURE_REASON_INTERNAL to ProvisioningErrorCode.INTERNAL,
        )

        expected.forEach { (failure, code) ->
            assertEquals(code, failure.toUiError().code)
        }
    }

    @Test
    fun mapsConnectionAndProtocolErrorsWithoutExposingRawDetails() {
        assertEquals(
            ProvisioningErrorCode.CONNECTION_TIMEOUT,
            TimeoutException("raw timeout").toUiError().code,
        )
        assertEquals(
            ProvisioningErrorCode.BLUETOOTH_PERMISSION,
            ProvisioningConnectionException.PermissionDenied().toUiError().code,
        )
        assertEquals(
            ProvisioningErrorCode.BLUETOOTH_DISABLED,
            ProvisioningConnectionException.BluetoothDisabled().toUiError().code,
        )
        assertEquals(
            ProvisioningErrorCode.DEVICE_NOT_FOUND,
            ProvisioningConnectionException.DeviceNotFound().toUiError().code,
        )
        assertEquals(
            ProvisioningErrorCode.SECURITY_AUTHENTICATION,
            ProvisioningConnectionException.SecurityAuthentication().toUiError().code,
        )
        assertEquals(
            ProvisioningErrorCode.BLUETOOTH_PERMISSION,
            SecurityException("permission revoked").toUiError().code,
        )
        assertEquals(
            ProvisioningErrorCode.DEVICE_MISMATCH,
            ProvisioningCompatibilityException.DeviceMismatch().toUiError().code,
        )
        assertEquals(
            ProvisioningErrorCode.UNSUPPORTED_PROTOCOL,
            ProvisioningCompatibilityException.UnsupportedProtocol().toUiError().code,
        )

        val response = ProvisioningResponse.newBuilder()
            .setCode(ResponseCode.RESPONSE_CODE_BUSY)
            .build()
        assertEquals(
            ProvisioningErrorCode.BUSY,
            ProvisioningResponseException(ResponseCode.RESPONSE_CODE_BUSY, response).toUiError().code,
        )
    }
}
