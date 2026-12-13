package dev.camx.remote.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.camx.remote.client.isValidApiToken
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal sealed interface DecryptResult {
    data class Decrypted(val token: String, val needsMigration: Boolean) : DecryptResult
    data object Invalid : DecryptResult
}

internal interface TokenCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(stored: String): DecryptResult
}

/**
 * Encrypts API tokens at rest with an app-bound AES-256-GCM key in AndroidKeyStore.
 *
 * Stored format: `v1:<base64-iv>:<base64-ciphertext>`. Legacy unprefixed values are accepted on
 * read only when they pass [isValidApiToken] so upgrades migrate smoothly; corrupted or
 * key-invalidated entries return [DecryptResult.Invalid] so the user is re-prompted instead of
 * crashing.
 */
internal class AndroidKeyStoreTokenCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : TokenCipher {
    private val keyLock = Any()

    override fun encrypt(plaintext: String): String {
        val lookup = getOrCreateKey()
        return try {
            encryptWithKey(lookup.key, plaintext)
        } catch (e: GeneralSecurityException) {
            if (!lookup.preExisting) throw IOException("Unable to encrypt API token", e)
            encryptWithFreshKey(plaintext)
        } catch (e: ProviderException) {
            if (!lookup.preExisting) throw IOException("Unable to encrypt API token", e)
            encryptWithFreshKey(plaintext)
        }
    }

    override fun decrypt(stored: String): DecryptResult {
        if (!stored.startsWith(PREFIX_V1)) {
            return if (isValidApiToken(stored)) {
                DecryptResult.Decrypted(stored, needsMigration = true)
            } else {
                DecryptResult.Invalid
            }
        }
        val (iv, ciphertext) = decodeV1(stored) ?: return DecryptResult.Invalid
        val secretKey = findExistingKey() ?: return DecryptResult.Invalid
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plaintextBytes: ByteArray? = cipher.doFinal(ciphertext)
            val plaintext = plaintextBytes?.toString(Charsets.UTF_8) ?: return DecryptResult.Invalid
            if (isValidApiToken(plaintext)) {
                DecryptResult.Decrypted(plaintext, needsMigration = false)
            } else {
                DecryptResult.Invalid
            }
        } catch (_: GeneralSecurityException) {
            DecryptResult.Invalid
        } catch (_: ProviderException) {
            DecryptResult.Invalid
        } catch (_: IllegalArgumentException) {
            DecryptResult.Invalid
        }
    }

    private fun encryptWithKey(secretKey: SecretKey, plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val ciphertext: ByteArray? = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val iv: ByteArray? = cipher.iv
        if (iv == null || iv.size != GCM_IV_BYTES || ciphertext == null || ciphertext.size < GCM_TAG_BYTES) {
            throw IOException("AndroidKeyStore returned invalid AES-GCM output")
        }
        return encodeV1(iv, ciphertext)
    }

    private fun encryptWithFreshKey(plaintext: String): String {
        val freshKey = recreateKey()
        return try {
            encryptWithKey(freshKey, plaintext)
        } catch (e: GeneralSecurityException) {
            throw IOException("Unable to encrypt API token", e)
        } catch (e: ProviderException) {
            throw IOException("Unable to encrypt API token", e)
        }
    }

    private fun findExistingKey(): SecretKey? = synchronized(keyLock) {
        try {
            loadKeyStore().getKey(keyAlias, null) as? SecretKey
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ProviderException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun getOrCreateKey(): KeyLookup = synchronized(keyLock) {
        try {
            val keyStore = loadKeyStore()
            val existing = try {
                keyStore.getKey(keyAlias, null) as? SecretKey
            } catch (_: GeneralSecurityException) {
                deleteInvalidatedKey(keyStore)
                null
            } catch (_: ProviderException) {
                deleteInvalidatedKey(keyStore)
                null
            }
            if (existing != null) {
                KeyLookup(existing, preExisting = true)
            } else {
                KeyLookup(generateKey(), preExisting = false)
            }
        } catch (e: GeneralSecurityException) {
            throw IOException("Unable to access AndroidKeyStore", e)
        } catch (e: ProviderException) {
            throw IOException("Unable to access AndroidKeyStore", e)
        }
    }

    private fun recreateKey(): SecretKey = synchronized(keyLock) {
        try {
            val keyStore = loadKeyStore()
            deleteInvalidatedKey(keyStore)
            generateKey()
        } catch (e: GeneralSecurityException) {
            throw IOException("Unable to access AndroidKeyStore", e)
        } catch (e: ProviderException) {
            throw IOException("Unable to access AndroidKeyStore", e)
        }
    }

    private fun deleteInvalidatedKey(keyStore: KeyStore) {
        try {
            keyStore.deleteEntry(keyAlias)
        } catch (_: GeneralSecurityException) {
            // KeyStore already rejected the alias; generateKey() will surface any persistent error.
        } catch (_: ProviderException) {
            // Same as above for KeyMint/TEE provider failures.
        }
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(KEY_SIZE_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        val generated: SecretKey? = generator.generateKey()
        return generated ?: throw IOException("AndroidKeyStore returned null key")
    }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private data class KeyLookup(val key: SecretKey, val preExisting: Boolean)

    internal companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "dev.camx.remote.token.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val GCM_TAG_BITS = 128
        internal const val GCM_IV_BYTES = 12
        internal const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val PREFIX_V1 = "v1:"

        internal fun encodeV1(iv: ByteArray, ciphertext: ByteArray): String {
            val encoder = Base64.getEncoder().withoutPadding()
            return "$PREFIX_V1${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
        }

        internal fun decodeV1(stored: String): Pair<ByteArray, ByteArray>? {
            if (!stored.startsWith(PREFIX_V1)) return null
            val parts = stored.removePrefix(PREFIX_V1).split(':')
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
            val decoder = Base64.getDecoder()
            return try {
                val iv: ByteArray? = decoder.decode(parts[0])
                val ciphertext: ByteArray? = decoder.decode(parts[1])
                if (iv == null || iv.size != GCM_IV_BYTES || ciphertext == null || ciphertext.size < GCM_TAG_BYTES) {
                    null
                } else {
                    iv to ciphertext
                }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
