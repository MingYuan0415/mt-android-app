package com.microtech.link.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.Base64

private val Context.bindingJournalDataStore by preferencesDataStore(
    name = "device_link_journal",
    corruptionHandler = bindingJournalCorruptionHandler(),
)

class DataStoreBindingJournalStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) : BindingJournalStore {
    constructor(context: Context) : this(context.applicationContext.bindingJournalDataStore)

    override suspend fun load(): BindingJournal? {
        val preferences = dataStore.data.first()
        if (preferences[CORRUPTED] == true) {
            throw BindingJournalCorruptedException("binding journal backing file is corrupt")
        }
        val encoded = preferences[KEY] ?: return null
        return try {
            JournalCodec.decode(Base64.getDecoder().decode(encoded))
        } catch (error: Exception) {
            val corruption = BindingJournalCorruptedException(
                "binding journal payload is corrupt",
                error,
            )
            try {
                dataStore.edit { current ->
                    if (current[KEY] == encoded) current[CORRUPTED] = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (markerError: Exception) {
                corruption.addSuppressed(markerError)
            }
            throw corruption
        }
    }

    override suspend fun save(journal: BindingJournal) {
        dataStore.edit { preferences ->
            if (preferences[CORRUPTED] == true) {
                throw BindingJournalCorruptedException(
                    "explicit clear is required before saving a corrupt journal",
                )
            }
            val encoded = Base64.getEncoder().encodeToString(JournalCodec.encode(journal))
            preferences[KEY] = encoded
        }
    }

    override suspend fun clear() {
        dataStore.edit { preferences ->
            preferences.remove(KEY)
            preferences.remove(CORRUPTED)
        }
    }

    internal companion object {
        val KEY = stringPreferencesKey("journal")
        val CORRUPTED = booleanPreferencesKey("corrupt")
    }
}

internal fun bindingJournalCorruptionHandler(): ReplaceFileCorruptionHandler<Preferences> =
    ReplaceFileCorruptionHandler { preferencesOf(DataStoreBindingJournalStore.CORRUPTED to true) }
