package dev.camx.remote.app

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.camx.remote.client.isValidApiToken
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

private val Context.tokens by preferencesDataStore(
    name = "camx_tokens",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

internal interface TokenRepository {
    suspend fun get(deviceKey: String): String?
    suspend fun put(deviceKey: String, token: String)
    suspend fun remove(deviceKey: String)
}

/**
 * API tokens keyed by device id, encrypted at rest in app-private storage excluded from backup.
 * Tokens are never logged.
 */
class TokenStore internal constructor(
    private val store: DataStore<Preferences>,
    private val cipher: TokenCipher,
) : TokenRepository {
    constructor(context: Context) : this(
        store = (context.applicationContext ?: context).tokens,
        cipher = AndroidKeyStoreTokenCipher(),
    )

    override suspend fun get(deviceKey: String): String? {
        val stored = store.data
            .catch { e ->
                if (e is IOException) emit(emptyPreferences()) else throw e
            }
            .first()[key(deviceKey)]
            ?: return null
        return cipher.decrypt(stored)?.takeIf(::isValidApiToken)
    }

    override suspend fun put(deviceKey: String, token: String) {
        require(isValidApiToken(token)) { "Invalid API token" }
        val encrypted = try {
            cipher.encrypt(token)
        } catch (e: GeneralSecurityException) {
            throw IOException("Unable to encrypt API token", e)
        } catch (e: ProviderException) {
            throw IOException("Unable to encrypt API token", e)
        }
        store.edit { prefs ->
            prefs[key(deviceKey)] = encrypted
        }
    }

    override suspend fun remove(deviceKey: String) {
        store.edit { prefs ->
            prefs.remove(key(deviceKey))
        }
    }

    private fun key(deviceKey: String) = stringPreferencesKey("token:$deviceKey")
}
