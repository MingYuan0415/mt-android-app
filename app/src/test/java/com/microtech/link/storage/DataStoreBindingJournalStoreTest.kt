package com.microtech.link.storage

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class DataStoreBindingJournalStoreTest {
    @Test
    fun savesLoadsAndClearsJournal() = runTest {
        val dataStore = newDataStore(
            Files.createTempDirectory("journal-store").resolve("journal.preferences_pb"),
        )
        val store = DataStoreBindingJournalStore(dataStore)
        val journal = prepared()

        store.save(journal)
        assertEquals(BindingJournalState.PREPARED, store.load()?.state)

        store.clear()
        assertNull(store.load())
    }

    @Test
    fun corruptPayloadRequiresAndAllowsExplicitClear() = runTest {
        val dataStore = newDataStore(
            Files.createTempDirectory("journal-payload").resolve("journal.preferences_pb"),
        )
        dataStore.edit { it[DataStoreBindingJournalStore.KEY] = "not-base64" }
        val store = DataStoreBindingJournalStore(dataStore)

        assertTrue(runCatching { store.load() }.exceptionOrNull() is BindingJournalCorruptedException)
        assertTrue(runCatching { store.save(prepared()) }.exceptionOrNull() is BindingJournalCorruptedException)
        store.clear()
        assertNull(store.load())
    }

    @Test
    fun invalidJournalPayloadIsMarkedUntilExplicitClear() = runTest {
        val dataStore = newDataStore(
            Files.createTempDirectory("journal-codec").resolve("journal.preferences_pb"),
        )
        dataStore.edit {
            it[DataStoreBindingJournalStore.KEY] = Base64.getEncoder()
                .encodeToString("not-a-journal".toByteArray())
        }
        val store = DataStoreBindingJournalStore(dataStore)

        assertTrue(runCatching { store.load() }.exceptionOrNull() is BindingJournalCorruptedException)
        assertTrue(runCatching { store.save(prepared()) }.exceptionOrNull() is BindingJournalCorruptedException)

        store.clear()
        assertNull(store.load())
    }

    @Test
    fun corruptBackingFileIsMarkedUntilExplicitClear() = runTest {
        val file = Files.createTempDirectory("journal-file").resolve("journal.preferences_pb")
        Files.write(file, byteArrayOf(0x0f))
        val dataStore = newDataStore(file)
        val store = DataStoreBindingJournalStore(dataStore)

        assertTrue(runCatching { store.load() }.exceptionOrNull() is BindingJournalCorruptedException)
        assertTrue(runCatching { store.save(prepared()) }.exceptionOrNull() is BindingJournalCorruptedException)

        store.clear()
        assertNull(store.load())
    }

    private fun kotlinx.coroutines.test.TestScope.newDataStore(path: java.nio.file.Path) =
        PreferenceDataStoreFactory.create(
            corruptionHandler = bindingJournalCorruptionHandler(),
            scope = backgroundScope,
            produceFile = path::toFile,
        )

    private fun prepared(): BindingJournal = BindingJournal.NONE.prepare(
        bootId = 42,
        authorizationTxnId = 7,
        credentialId = (1..16).map(Int::toByte).toByteArray(),
        wrappedCredential = ByteArray(8) { 9 },
        expiresAtMillis = 10_000,
        nowMillis = 1_000,
    )
}
