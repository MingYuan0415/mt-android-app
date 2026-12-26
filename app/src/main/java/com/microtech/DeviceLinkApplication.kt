package com.microtech

import android.app.Application
import com.microtech.link.ble.V1BleTransport
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.storage.PreferredDeviceStore
import com.microtech.storage.SharedPreferencesDeviceStore
import kotlinx.coroutines.sync.Mutex

fun interface DeviceLinkClientFactory {
    fun create(): V1DeviceLinkClient
}

open class DeviceLinkApplication : Application() {
    open val deviceLinkClientFactory = DeviceLinkClientFactory {
        V1DeviceLinkClient(V1BleTransport(this))
    }

    internal var retentionNoticePending = false
    internal val fileOperationLock = Mutex()

    val preferredDeviceStore: PreferredDeviceStore by lazy {
        SharedPreferencesDeviceStore(getSharedPreferences("device_link_preferences", MODE_PRIVATE))
    }
}
