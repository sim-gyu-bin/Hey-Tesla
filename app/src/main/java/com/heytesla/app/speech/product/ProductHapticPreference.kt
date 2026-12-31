package com.heytesla.app.speech.product

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.first

/** 앱 runtime 한 개에 한 저장소. 계측 runtime은 독립 marker 이름으로 분리한다. */
internal class ProductHapticPreference(context: Context, name: String) {
    private val key = booleanPreferencesKey("product_voice_haptics_enabled")
    private val store = PreferenceDataStoreFactory.create {
        context.preferencesDataStoreFile("${name}_voice_feedback")
    }

    suspend fun read(): Boolean = store.data.first()[key] ?: true
    suspend fun write(enabled: Boolean) { store.edit { it[key] = enabled } }
}
