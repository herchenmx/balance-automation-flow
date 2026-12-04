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
        // YAXI ticket (JWT, shared for all polls)
        val TICKET_JWT = stringPreferencesKey("ticket_jwt")
        val TICKET_ID = stringPreferencesKey("ticket_id")
        val TICKET_EXPIRY_SEC = longPreferencesKey("ticket_expiry_sec")

        // Key-settlement state (cached independently of ticket, refreshed every 23h)
        val SETTLEMENT_CREATED_AT_MS = longPreferencesKey("settlement_created_at_ms")
        val CLIENT_PRIVATE_KEY_B64 = stringPreferencesKey("client_private_key_b64")
        val CLIENT_PUBLIC_KEY_B64 = stringPreferencesKey("client_public_key_b64")
        val SERVER_PUBLIC_KEY_B64 = stringPreferencesKey("server_public_key_b64")
        val SESSION_ID_B64 = stringPreferencesKey("session_id_b64")

        // C24 connection (after PSD2 auth)
        val CONNECTION_DATA_B64 = stringPreferencesKey("connection_data_b64")
        val AUTH_CONTEXT_B64 = stringPreferencesKey("auth_context_b64") // temp during PSD2 flow

        // Poll results
        val LAST_BALANCE = stringPreferencesKey("last_balance")
        val LAST_SUCCESSFUL_POLL_MS = longPreferencesKey("last_successful_poll_ms")
        val LAST_ERROR = stringPreferencesKey("last_error") // "yaxi_auth" | "bank_session" | "network:..." | ""

        // User settings
        val POLL_INTERVAL_MINUTES = intPreferencesKey("poll_interval_minutes")
        val PHONE_NUMBER = stringPreferencesKey("phone_number")
        val POLLING_ENABLED = booleanPreferencesKey("polling_enabled")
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

    suspend fun clearSettlementCache() {
        context.dataStore.edit {
            it.remove(Keys.SETTLEMENT_CREATED_AT_MS)
            it.remove(Keys.CLIENT_PRIVATE_KEY_B64)
            it.remove(Keys.CLIENT_PUBLIC_KEY_B64)
            it.remove(Keys.SERVER_PUBLIC_KEY_B64)
            it.remove(Keys.SESSION_ID_B64)
        }
    }

    suspend fun clearAuth() {
        context.dataStore.edit {
            it.remove(Keys.CONNECTION_DATA_B64)
            it.remove(Keys.AUTH_CONTEXT_B64)
            it.remove(Keys.LAST_BALANCE)
            it.remove(Keys.LAST_SUCCESSFUL_POLL_MS)
            it.remove(Keys.LAST_ERROR)
        }
    }
}
