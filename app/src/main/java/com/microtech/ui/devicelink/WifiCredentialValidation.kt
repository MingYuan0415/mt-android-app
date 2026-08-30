package com.microtech.ui.devicelink

import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.WifiSecurity

data class WifiCredentialValidation(
    val ssidError: String? = null,
    val passwordError: String? = null,
) {
    val valid: Boolean get() = ssidError == null && passwordError == null
}

fun validateWifiCredentials(
    ssid: String,
    password: String,
    security: WifiSecurity,
): WifiCredentialValidation {
    val ssidBytes = ssid.encodeToByteArray()
    val ssidError = when {
        ssid.isEmpty() -> "请输入 SSID"
        ssidBytes.size > V1Contract.MAX_SSID_BYTES -> "SSID 不能超过 ${V1Contract.MAX_SSID_BYTES} 字节"
        ssid.any { it.isISOControl() } -> "SSID 不能包含控制字符"
        else -> null
    }
    val passwordError = when (security) {
        WifiSecurity.OPEN -> if (password.isEmpty()) null else "开放网络的密码必须为空"
        WifiSecurity.PERSONAL -> {
            when {
                password.length !in V1Contract.MIN_PERSONAL_PASSWORD_BYTES..V1Contract.MAX_PERSONAL_PASSWORD_BYTES ->
                    "个人网络密码长度必须为 ${V1Contract.MIN_PERSONAL_PASSWORD_BYTES} 至 ${V1Contract.MAX_PERSONAL_PASSWORD_BYTES} 字节"
                password.any { it.code !in 0x20..0x7e } ->
                    "个人网络密码只能使用可打印 ASCII 字符"
                else -> null
            }
        }
    }
    return WifiCredentialValidation(ssidError, passwordError)
}
