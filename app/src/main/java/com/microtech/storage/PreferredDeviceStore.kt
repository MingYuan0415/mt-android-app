package com.microtech.storage

import android.content.SharedPreferences
import androidx.core.content.edit

data class PreferredDevice(val address: String, val name: String?)

interface PreferredDeviceStore {
    var device: PreferredDevice?
}

internal class SharedPreferencesDeviceStore(
    private val preferences: SharedPreferences,
) : PreferredDeviceStore {
    override var device: PreferredDevice?
        get() = preferences.getString(ADDRESS, null)?.let { PreferredDevice(it, preferences.getString(NAME, null)) }
        set(value) {
            preferences.edit {
                putString(ADDRESS, value?.address)
                putString(NAME, value?.name)
            }
        }

    private companion object {
        const val ADDRESS = "preferred_device_address"
        const val NAME = "preferred_device_name"
    }
}
