package com.microtech.storage

import android.content.SharedPreferences
import androidx.core.content.edit

data class PreferredDevice(val address: String, val name: String?)

interface PreferredDeviceStore {
    var device: PreferredDevice?
    fun keepConnected(peer: String): Boolean
    fun setKeepConnected(peer: String, enabled: Boolean)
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

    override fun keepConnected(peer: String) = preferences.getBoolean("keep_connected.$peer", false)

    override fun setKeepConnected(peer: String, enabled: Boolean) {
        preferences.edit {
            if (enabled) putBoolean("keep_connected.$peer", true) else remove("keep_connected.$peer")
        }
    }

    private companion object {
        const val ADDRESS = "preferred_device_address"
        const val NAME = "preferred_device_name"
    }
}
