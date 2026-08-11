package com.microtech.link.storage

import android.content.Context
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.bindingJournalDataStore by preferencesDataStore(name = "device_link_journal")

class DataStoreBindingJournalStore(
    context: Context,
) : BindingJournalStore {
    private val dataStore = context.applicationContext.bindingJournalDataStore

    override suspend fun load(): BindingJournal? {
        val encoded = dataStore.data.first()[KEY] ?: return null
        return JournalCodec.decode(Base64.decode(encoded, Base64.NO_WRAP))
    }

    override suspend fun save(journal: BindingJournal) {
        dataStore.edit { preferences ->
            val encoded = Base64.encodeToString(JournalCodec.encode(journal), Base64.NO_WRAP)
            preferences[KEY] = encoded
        }
    }

    override suspend fun clear() {
        dataStore.edit { preferences -> preferences.remove(KEY) }
    }

    private companion object {
        val KEY = stringPreferencesKey("journal")
    }
}
