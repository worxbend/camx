package dev.camx.remote.app

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.tokens by preferencesDataStore(name = "camx_tokens")

/**
 * API tokens keyed by device id, in app-private storage excluded from backup.
 * Tokens are never logged.
 */
class TokenStore(private val context: Context) {
    suspend fun get(deviceKey: String): String? = context.tokens.data.first()[key(deviceKey)]

    suspend fun put(deviceKey: String, token: String) {
        context.tokens.edit { it[key(deviceKey)] = token }
    }

    suspend fun remove(deviceKey: String) {
        context.tokens.edit { it.remove(key(deviceKey)) }
    }

    private fun key(deviceKey: String) = stringPreferencesKey("token:$deviceKey")
}
