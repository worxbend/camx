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
    data class Decrypted(val token: String, val needsMigration: Boolean) : DecryptResult {
        override fun toString(): String =
            "Decrypted(token=[REDACTED], needsMigration=$needsMigration)"
    }

    data object Invalid : DecryptResult
}

internal interface TokenCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(stored: String): DecryptResult
}

internal class V1Payload(
    val iv: ByteArray,
    val ciphertext: ByteArray,
) {
    operator fun component1(): ByteArray = iv
    operator fun component2(): ByteArray = ciphertext
}

internal interface TokenKeyBackend {
    fun loadKey(): SecretKey?
    fun deleteKey()
    fun generateKey(): SecretKey
}

internal inline fun <T> catchingKeyStoreError(
    onError: (Exception) -> T,
    block: () -> T,
): T = try {
    block()
} catch (e: GeneralSecurityException) {
    onError(e)
} catch (e: ProviderException) {
    onError(e)
}

/**
 * Encrypts API tokens at rest with an app-bound AES-256-GCM key in AndroidKeyStore.
 *
 * Stored format: `v1:<base64-iv>:<base64-ciphertext>`. Legacy unprefixed values are accepted on
 * read only when they pass [isValidApiToken] so upgrades migrate smoothly; corrupted or
 * key-invalidated entries return [DecryptResult.Invalid] so the user is re-prompted instead of
 * crashing.
 */
internal class AndroidKeyStoreTokenCipher internal constructor(
    private val keyBackend: TokenKeyBackend,
) : TokenCipher {
    constructor(keyAlias: String = DEFAULT_KEY_ALIAS) : this(AndroidKeyStoreBackend(keyAlias))

    private val keyLock = Any()
    private var keyGeneration = 0L

    override fun encrypt(plaintext: String): String {
        val lookup = getOrCreateKey()
        return catchingKeyStoreError(
            onError = { error ->
                if (!lookup.preExisting) {
                    throw IOException("Unable to encrypt API token", error)
                }
                encryptWithFreshKey(plaintext, lookup.generation)
            },
        ) {
            encryptWithKey(lookup.key, plaintext)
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
        return decryptWithKey(secretKey, iv, ciphertext)
    }

    private fun encryptWithKey(secretKey: SecretKey, plaintext: String): String {
        val plaintextBytes = plaintext.toByteArray(Charsets.UTF_8)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val ciphertext: ByteArray? = cipher.doFinal(plaintextBytes)
            val iv: ByteArray? = cipher.iv
            if (iv == null || ciphertext == null || !isValidGcmParts(iv, ciphertext)) {
                throw IOException("AndroidKeyStore returned invalid AES-GCM output")
            }
            encodeV1(iv, ciphertext)
        } finally {
            plaintextBytes.fill(0)
        }
    }

    private fun decryptWithKey(
        secretKey: SecretKey,
        iv: ByteArray,
        ciphertext: ByteArray,
    ): DecryptResult = catchingKeyStoreError(onError = { DecryptResult.Invalid }) {
        var plaintextBytes: ByteArray? = null
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val decrypted: ByteArray? = cipher.doFinal(ciphertext)
            plaintextBytes = decrypted
            val plaintext = decrypted?.toString(Charsets.UTF_8)
                ?: return@catchingKeyStoreError DecryptResult.Invalid
            if (isValidApiToken(plaintext)) {
                DecryptResult.Decrypted(plaintext, needsMigration = false)
            } else {
                DecryptResult.Invalid
            }
        } catch (_: IllegalArgumentException) {
            DecryptResult.Invalid
        } finally {
            plaintextBytes?.fill(0)
        }
    }

    private fun encryptWithFreshKey(plaintext: String, failedGeneration: Long): String {
        val freshKey = recreateKey(failedGeneration)
        return catchingKeyStoreError(
            onError = { error -> throw IOException("Unable to encrypt API token", error) },
        ) {
            encryptWithKey(freshKey, plaintext)
        }
    }

    private fun findExistingKey(): SecretKey? = synchronized(keyLock) {
        try {
            catchingKeyStoreError(onError = { null }) {
                keyBackend.loadKey()
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun getOrCreateKey(): KeyLookup = synchronized(keyLock) {
        catchingKeyStoreError(
            onError = { error -> throw IOException("Unable to access AndroidKeyStore", error) },
        ) {
            val existing = catchingKeyStoreError(
                onError = {
                    deleteInvalidatedKey()
                    null
                },
            ) {
                keyBackend.loadKey()
            }
            if (existing != null) {
                KeyLookup(existing, preExisting = true, generation = keyGeneration)
            } else {
                val generated = keyBackend.generateKey()
                keyGeneration += 1
                KeyLookup(generated, preExisting = false, generation = keyGeneration)
            }
        }
    }

    private fun recreateKey(failedGeneration: Long): SecretKey = synchronized(keyLock) {
        catchingKeyStoreError(
            onError = { error -> throw IOException("Unable to access AndroidKeyStore", error) },
        ) {
            // Another thread already rotated past failedGeneration; reuse its key instead of deleting it.
            if (keyGeneration != failedGeneration) {
                keyBackend.loadKey()?.let { return@catchingKeyStoreError it }
            } else {
                deleteInvalidatedKey()
            }
            val generated = keyBackend.generateKey()
            keyGeneration += 1
            generated
        }
    }

    private fun deleteInvalidatedKey() {
        catchingKeyStoreError(
            onError = {
                // KeyStore already rejected the alias; generateKey() will surface any persistent error.
            },
        ) {
            keyBackend.deleteKey()
        }
    }

    private data class KeyLookup(
        val key: SecretKey,
        val preExisting: Boolean,
        val generation: Long,
    )

    internal companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "dev.camx.remote.token.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val GCM_TAG_BITS = 128
        internal const val GCM_IV_BYTES = 12
        internal const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val PREFIX_V1 = "v1:"

        private fun isValidGcmParts(iv: ByteArray?, ciphertext: ByteArray?): Boolean =
            iv != null && iv.size == GCM_IV_BYTES && ciphertext != null && ciphertext.size >= GCM_TAG_BYTES

        internal fun encodeV1(iv: ByteArray, ciphertext: ByteArray): String {
            val encoder = Base64.getEncoder().withoutPadding()
            return "$PREFIX_V1${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
        }

        internal fun decodeV1(stored: String): V1Payload? {
            if (!stored.startsWith(PREFIX_V1)) return null
            val parts = stored.removePrefix(PREFIX_V1).split(':')
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
            val decoder = Base64.getDecoder()
            return try {
                val iv: ByteArray? = decoder.decode(parts[0])
                val ciphertext: ByteArray? = decoder.decode(parts[1])
                if (iv == null || ciphertext == null || !isValidGcmParts(iv, ciphertext)) {
                    null
                } else {
                    V1Payload(iv, ciphertext)
                }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    private class AndroidKeyStoreBackend(
        private val keyAlias: String,
    ) : TokenKeyBackend {
        override fun loadKey(): SecretKey? =
            loadKeyStore().getKey(keyAlias, null) as? SecretKey

        override fun deleteKey() {
            loadKeyStore().deleteEntry(keyAlias)
        }

        override fun generateKey(): SecretKey {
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
    }
}
