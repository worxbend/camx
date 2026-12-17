package dev.camx.remote.app

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.camx.remote.client.isValidApiToken
import dev.camx.remote.discovery.FoundDevice
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.IOException

private val Context.tokens by preferencesDataStore(
    name = "camx_tokens",
    corruptionHandler = resetOnCorruption,
)

/**
 * Storage key for [this] camera's API token. Beacon ids are unauthenticated: anyone on the Wi-Fi can advertise
 * a saved camera's id from another address. A discovered camera's token is therefore bound to the address it
 * was entered for, so a beacon from a new address gets a token prompt naming that address instead of the saved
 * token. Manual cameras are keyed by their address already.
 */
internal val FoundDevice.tokenKey: String
    get() = if (isManual) key else "$key@$host:$port"

internal interface TokenRepository {
    suspend fun get(deviceKey: String): String?
    suspend fun put(deviceKey: String, token: String)
    suspend fun remove(deviceKey: String)
}

/**
 * API tokens keyed by [tokenKey], encrypted at rest in app-private storage excluded from backup.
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
            catchingKeyStoreError(
                onError = { error -> throw IOException("Unable to encrypt API token", error) },
            ) {
                cipher.encrypt(token)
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
            catchingKeyStoreError(
                onError = {
                    // KeyStore/KeyMint unavailable; keep read non-fatal and retry migration next read.
                },
            ) {
                val encrypted = cipher.encrypt(token)
                store.edit { prefs ->
                    if (prefs[prefKey] == expectedStored) {
                        prefs[prefKey] = encrypted
                    }
                }
            }
        } catch (_: IOException) {
            // Best-effort migration: return the valid legacy token and retry on the next read.
        }
    }

    private fun key(deviceKey: String) = stringPreferencesKey("token:$deviceKey")
}
