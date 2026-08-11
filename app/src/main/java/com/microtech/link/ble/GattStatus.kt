package com.microtech.link.ble

import com.microtech.link.LinkException

/**
 * Maps Android GATT callback statuses to the transport error contract.
 *
 * Android reports ATT security failures through the same callback status used
 * for other GATT operations, so preserving the distinction avoids turning a
 * device-side security rejection into a generic wire error.
 */
internal fun gattFailure(operation: String, status: Int): LinkException = when (status) {
    GATT_INSUFFICIENT_AUTHENTICATION,
    GATT_INSUFFICIENT_AUTHORIZATION,
    GATT_INSUFFICIENT_ENCRYPTION,
    GATT_INSUFFICIENT_ENCRYPTION_KEY_SIZE,
    -> LinkException.GattSecurity(
        status = status,
        message = "$operation rejected by GATT security (status=$status)",
    )
    else -> LinkException.InvalidWire("$operation failed with status $status")
}

private const val GATT_INSUFFICIENT_AUTHENTICATION = 0x05
private const val GATT_INSUFFICIENT_AUTHORIZATION = 0x08
private const val GATT_INSUFFICIENT_ENCRYPTION_KEY_SIZE = 0x0c
private const val GATT_INSUFFICIENT_ENCRYPTION = 0x0f
