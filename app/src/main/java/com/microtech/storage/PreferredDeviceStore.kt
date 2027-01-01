package com.microtech.storage

import android.content.SharedPreferences
import androidx.core.content.edit

data class PreferredDevice(
    val address: String,
    val name: String?,
    val bindingId: String? = null,
)

interface PreferredDeviceStore {
    var device: PreferredDevice?
    fun keepConnected(peer: String): Boolean
    fun setKeepConnected(peer: String, enabled: Boolean)
}

internal class SharedPreferencesDeviceStore(
    private val preferences: SharedPreferences,
) : PreferredDeviceStore {
    override var device: PreferredDevice?
        get() = preferences.getString(ADDRESS, null)?.let {
            PreferredDevice(
                it,
                preferences.getString(NAME, null),
                preferences.getString(BINDING, null),
            )
        }
        set(value) {
            preferences.edit {
                putString(ADDRESS, value?.address)
                putString(NAME, value?.name)
                putString(BINDING, value?.bindingId)
            }
        }

    override fun keepConnected(peer: String) = preferences.getBoolean("$KEEP_CONNECTED_PREFIX$peer", false)

    override fun setKeepConnected(peer: String, enabled: Boolean) {
        preferences.edit {
            if (enabled) putBoolean("$KEEP_CONNECTED_PREFIX$peer", true) else remove("$KEEP_CONNECTED_PREFIX$peer")
        }
    }

    private companion object {
        const val ADDRESS = "preferred_device_address"
        const val NAME = "preferred_device_name"
        const val BINDING = "preferred_device_binding"
        const val KEEP_CONNECTED_PREFIX = "keep_connected."
    }
}
