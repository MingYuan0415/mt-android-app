package com.microtech

import android.app.Application
import com.microtech.link.DeviceLinkRepository
import com.microtech.link.ble.BleLinkTransport
import com.microtech.link.storage.DataStoreBindingJournalStore
import com.microtech.link.storage.KeystoreCredentialVault

class DeviceLinkApplication : Application() {
    lateinit var deviceLinkRepository: DeviceLinkRepository
        private set

    override fun onCreate() {
        super.onCreate()
        val journalStore = DataStoreBindingJournalStore(this)
        deviceLinkRepository = DeviceLinkRepository(
            transportFactory = { discriminator -> BleLinkTransport(this, discriminator) },
            vault = KeystoreCredentialVault(),
            journalStore = journalStore,
        )
        deviceLinkRepository.initialize()
    }
}
