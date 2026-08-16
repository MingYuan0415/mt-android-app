package com.microtech

import android.app.Application
import android.util.Log
import com.microtech.link.DeviceLinkRepository
import com.microtech.link.LinkDiagnosticSink
import com.microtech.link.ble.BleLinkTransport
import com.microtech.link.storage.DataStoreBindingJournalStore
import com.microtech.link.storage.KeystoreCredentialVault
import com.microtech.link.toLogMessage

class DeviceLinkApplication : Application() {
    lateinit var deviceLinkRepository: DeviceLinkRepository
        private set

    override fun onCreate() {
        super.onCreate()
        val journalStore = DataStoreBindingJournalStore(this)
        deviceLinkRepository = DeviceLinkRepository(
            transportFactory = { discriminator, publicDiscovery, publicInstanceId ->
                BleLinkTransport(this, discriminator, publicDiscovery, publicInstanceId)
            },
            vault = KeystoreCredentialVault(),
            journalStore = journalStore,
            diagnosticSink = LinkDiagnosticSink { event ->
                Log.w(REPOSITORY_LOG_TAG, event.toLogMessage())
            },
        )
        deviceLinkRepository.initialize()
    }

    private companion object {
        const val REPOSITORY_LOG_TAG = "DeviceLink.Repository"
    }
}
