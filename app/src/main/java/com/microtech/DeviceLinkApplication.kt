package com.microtech

import android.app.Application
import androidx.core.content.edit
import com.microtech.link.v1.V1BleTransport
import com.microtech.link.v1.V1DeviceLinkClient

fun interface DeviceLinkClientFactory {
    fun create(): V1DeviceLinkClient
}

interface PreferredDeviceStore {
    var address: String?
}

class DeviceLinkApplication : Application() {
    val deviceLinkClientFactory = DeviceLinkClientFactory {
        V1DeviceLinkClient(V1BleTransport(this))
    }

    val preferredDeviceStore: PreferredDeviceStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val preferences = getSharedPreferences("device_link_preferences", MODE_PRIVATE)
        object : PreferredDeviceStore {
            override var address: String?
                get() = preferences.getString("preferred_device_address", null)
                set(value) {
                    preferences.edit {
                        if (value == null) remove("preferred_device_address")
                        else putString("preferred_device_address", value)
                    }
                }
        }
    }
}
