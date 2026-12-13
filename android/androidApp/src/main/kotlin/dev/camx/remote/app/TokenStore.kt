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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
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
internal class TokenStore internal constructor(
    private val store: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TokenRepository {
    constructor(context: Context) : this(
        store = (context.applicationContext ?: context).tokens,
        cipher = AndroidKeyStoreTokenCipher(),
    )

    override suspend fun get(deviceKey: String): String? {
        val prefKey = key(deviceKey)
        val stored = store.data.first()[prefKey] ?: return null
        return withContext(ioDispatcher) {
            val decrypted = cipher.decrypt(stored) as? DecryptResult.Decrypted
                ?: return@withContext null
            val token = decrypted.token.takeIf(::isValidApiToken)
                ?: return@withContext null
            if (decrypted.needsMigration) {
                migratePlaintextToken(prefKey, stored, token)
            }
            token
        }
    }

    override suspend fun put(deviceKey: String, token: String) {
        require(isValidApiToken(token)) { "Invalid API token" }
        val encrypted = withContext(ioDispatcher) {
            try {
                cipher.encrypt(token)
            } catch (e: GeneralSecurityException) {
                throw IOException("Unable to encrypt API token", e)
            } catch (e: ProviderException) {
                throw IOException("Unable to encrypt API token", e)
            }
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

    private suspend fun migratePlaintextToken(
        prefKey: Preferences.Key<String>,
        expectedStored: String,
        token: String,
    ) {
        try {
            val encrypted = cipher.encrypt(token)
            store.edit { prefs ->
                if (prefs[prefKey] == expectedStored) {
                    prefs[prefKey] = encrypted
                }
            }
        } catch (_: IOException) {
            // Best-effort migration: return the valid legacy token and retry on the next read.
        } catch (_: GeneralSecurityException) {
            // KeyStore temporarily unavailable; keep read non-fatal.
        } catch (_: ProviderException) {
            // KeyMint/TEE provider failure; keep read non-fatal.
        }
    }

    private fun key(deviceKey: String) = stringPreferencesKey("token:$deviceKey")
}
