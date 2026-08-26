package com.microtech

import android.app.Application
import com.microtech.link.v1.V1BleTransport
import com.microtech.link.v1.V1DeviceLinkClient

class DeviceLinkApplication : Application() {
    val deviceLinkClient: V1DeviceLinkClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        V1DeviceLinkClient(V1BleTransport(this))
    }
}