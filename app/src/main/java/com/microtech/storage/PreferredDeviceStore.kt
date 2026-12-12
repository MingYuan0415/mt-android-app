package com.microtech.storage

import android.content.SharedPreferences
import androidx.core.content.edit

interface PreferredDeviceStore {
    var address: String?
}

internal class SharedPreferencesDeviceStore(
    private val preferences: SharedPreferences,
) : PreferredDeviceStore {
    override var address: String?
        get() = preferences.getString(KEY, null)
        set(value) {
            preferences.edit {
                if (value == null) remove(KEY) else putString(KEY, value)
            }
        }

    private companion object {
        const val KEY = "preferred_device_address"
    }
}
