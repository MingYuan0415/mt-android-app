package com.microtech

import android.app.Application
import com.microtech.link.v3.V3BleTransport
import com.microtech.link.v3.V3DeviceLinkClient

class DeviceLinkApplication : Application() {
    val deviceLinkClient: V3DeviceLinkClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        V3DeviceLinkClient(V3BleTransport(this))
    }
}
