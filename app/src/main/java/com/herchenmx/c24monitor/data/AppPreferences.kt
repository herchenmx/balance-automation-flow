package com.herchenmx.c24monitor.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "app_prefs")

class AppPreferences(private val context: Context) {

    object Keys {
        // C24 connection (after PSD2 auth)
        val CONNECTION_DATA_JSON = stringPreferencesKey("connection_data_json")
        val AUTH_CONTEXT_JSON = stringPreferencesKey("auth_context_json") // temp during PSD2 flow
        val AUTH_TICKET_JWT = stringPreferencesKey("auth_ticket_jwt")     // temp during PSD2 flow

        // Poll results
        val LAST_BALANCE = stringPreferencesKey("last_balance")
        val LAST_SUCCESSFUL_POLL_MS = longPreferencesKey("last_successful_poll_ms")
        val LAST_ERROR = stringPreferencesKey("last_error")

        // User settings
        val POLL_INTERVAL_MINUTES = intPreferencesKey("poll_interval_minutes")
        val PHONE_NUMBER = stringPreferencesKey("phone_number")
        val IBAN = stringPreferencesKey("iban")
        val POLLING_ENABLED = booleanPreferencesKey("polling_enabled")
        val C24_MOBILE_NUMBER = stringPreferencesKey("c24_mobile_number")
        val C24_PIN = stringPreferencesKey("c24_pin")
        val ACTIVE_HOURS_START = intPreferencesKey("active_hours_start")
        val ACTIVE_HOURS_END = intPreferencesKey("active_hours_end")
    }

    suspend fun <T> get(key: Preferences.Key<T>): T? =
        context.dataStore.data.first()[key]

    suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        context.dataStore.edit { it[key] = value }
    }

    suspend fun <T> clear(key: Preferences.Key<T>) {
        context.dataStore.edit { it.remove(key) }
    }

    fun <T> observe(key: Preferences.Key<T>): Flow<T?> =
        context.dataStore.data.map { it[key] }

    fun <T> observeWithDefault(key: Preferences.Key<T>, default: T): Flow<T> =
        context.dataStore.data.map { it[key] ?: default }

    suspend fun clearAuth() {
        context.dataStore.edit {
            it.remove(Keys.CONNECTION_DATA_JSON)
            it.remove(Keys.AUTH_CONTEXT_JSON)
            it.remove(Keys.AUTH_TICKET_JWT)
            it.remove(Keys.LAST_BALANCE)
            it.remove(Keys.LAST_SUCCESSFUL_POLL_MS)
            it.remove(Keys.LAST_ERROR)
        }
    }
}
