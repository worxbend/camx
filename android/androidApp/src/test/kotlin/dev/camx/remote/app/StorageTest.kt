package dev.camx.remote.app

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.camx.remote.client.isValidApiToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StorageTest {
    private suspend fun withTempDataStore(
        fileName: String,
        preSeedCorruptBytes: ByteArray? = null,
        block: suspend (DataStore<Preferences>, File) -> Unit,
    ) {
        val dir = Files.createTempDirectory("camx-storage-test").toFile()
        val file = File(dir, "$fileName.preferences_pb")
        if (preSeedCorruptBytes != null) {
            file.writeBytes(preSeedCorruptBytes)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { file },
            )
            block(store, file)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun tokenStoreIsolatesKeysEncryptsAtRestAndRemovesCleanly() = runTest {
        withTempDataStore("tokens") { store, file ->
            val cipher = JvmAesGcmTokenCipher()
            val tokenStore = TokenStore(store, cipher)

            assertNull(tokenStore.get("cam-a"))
            tokenStore.put("cam-a", "alpha-token-123")
            tokenStore.put("cam-b", "beta-token-456")

            assertEquals("alpha-token-123", tokenStore.get("cam-a"))
            assertEquals("beta-token-456", tokenStore.get("cam-b"))

            val rawOnDisk = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(rawOnDisk.contains("alpha-token-123"), "plaintext token must not appear on disk")
            assertFalse(rawOnDisk.contains("beta-token-456"), "plaintext token must not appear on disk")

            val storedValue = assertNotNull(store.data.first()[stringPreferencesKey("token:cam-a")])
            assertTrue(storedValue.startsWith("v1:"))

            tokenStore.remove("cam-a")
            assertNull(tokenStore.get("cam-a"))
            assertEquals("beta-token-456", tokenStore.get("cam-b"))
        }
    }

    @Test
    fun tokenStoreMigratesLegacyPlaintextOnReadAndHandlesUndecryptableFallback() = runTest {
        withTempDataStore("tokens-migration") { store, file ->
            val cipher = JvmAesGcmTokenCipher()
            val tokenStore = TokenStore(store, cipher)

            // Seed legacy unprefixed plaintext entries directly in DataStore.
            store.edit { prefs ->
                prefs[stringPreferencesKey("token:legacy-ok")] = "legacy_valid_token"
                prefs[stringPreferencesKey("token:legacy-bad")] = "has space invalid"
                prefs[stringPreferencesKey("token:corrupt-v1")] = "v1:AAAA:BBBB"
            }

            assertEquals("legacy_valid_token", tokenStore.get("legacy-ok"))
            val migratedOnRead = assertNotNull(store.data.first()[stringPreferencesKey("token:legacy-ok")])
            assertTrue(migratedOnRead.startsWith("v1:"), "legacy plaintext token should re-encrypt on read")
            val rawOnDisk = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(rawOnDisk.contains("legacy_valid_token"), "migrated token must not remain plaintext on disk")

            // Subsequent reads decrypt the v1 payload without rewriting it.
            assertEquals("legacy_valid_token", tokenStore.get("legacy-ok"))
            assertEquals(migratedOnRead, store.data.first()[stringPreferencesKey("token:legacy-ok")])

            assertNull(tokenStore.get("legacy-bad"))
            assertNull(tokenStore.get("corrupt-v1"))

            // A different key (simulating key rotation / invalidation) yields null rather than crashing.
            val rotatedStore = TokenStore(store, JvmAesGcmTokenCipher())
            assertNull(rotatedStore.get("legacy-ok"))
        }
    }

    @Test
    fun tokenStoreReturnsLegacyTokenWhenReadMigrationFails() = runTest {
        val failures: List<() -> Throwable> = listOf(
            { IOException("disk busy") },
            { GeneralSecurityException("keystore locked") },
            { ProviderException("KeyMint unavailable") },
        )
        for ((index, failure) in failures.withIndex()) {
            withTempDataStore("tokens-migration-fail-$index") { store, _ ->
                store.edit { prefs ->
                    prefs[stringPreferencesKey("token:legacy-ok")] = "legacy_valid_token"
                }
                val failingEncryptCipher = object : TokenCipher {
                    override fun encrypt(plaintext: String): String = throw failure()
                    override fun decrypt(stored: String): DecryptResult =
                        DecryptResult.Decrypted(stored, needsMigration = true)
                }
                val tokenStore = TokenStore(store, failingEncryptCipher)

                assertEquals("legacy_valid_token", tokenStore.get("legacy-ok"))
                assertEquals(
                    "legacy_valid_token",
                    store.data.first()[stringPreferencesKey("token:legacy-ok")],
                )
            }
        }
    }

    @Test
    fun tokenStoreDispatchesCipherWorkToIoDispatcher() = runTest {
        val ioThreadName = "camx-token-io-test"
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, ioThreadName) }
        val ioDispatcher = executor.asCoroutineDispatcher()
        try {
            withTempDataStore("tokens-dispatcher") { store, _ ->
                val delegate = JvmAesGcmTokenCipher()
                val encryptThreads = mutableListOf<String>()
                val decryptThreads = mutableListOf<String>()
                val recordingCipher = object : TokenCipher {
                    override fun encrypt(plaintext: String): String {
                        encryptThreads += Thread.currentThread().name
                        return delegate.encrypt(plaintext)
                    }

                    override fun decrypt(stored: String): DecryptResult {
                        decryptThreads += Thread.currentThread().name
                        return delegate.decrypt(stored)
                    }
                }
                val tokenStore = TokenStore(store, recordingCipher, ioDispatcher)

                tokenStore.put("cam-1", "token-one")
                assertEquals("token-one", tokenStore.get("cam-1"))

                store.edit { prefs ->
                    prefs[stringPreferencesKey("token:legacy")] = "legacy-token"
                }
                assertEquals("legacy-token", tokenStore.get("legacy"))

                assertEquals(listOf(ioThreadName, ioThreadName), encryptThreads)
                assertEquals(listOf(ioThreadName, ioThreadName), decryptThreads)
            }
        } finally {
            ioDispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun tokenStoreValidatesTokensWrapsCipherErrorsRecoversFromCorruptionAndPropagatesIoErrors() = runTest {
        withTempDataStore(
            fileName = "tokens-corrupt",
            preSeedCorruptBytes = byteArrayOf(0x00, 0xFF.toByte(), 0x13, 0x37, 0x42),
        ) { store, _ ->
            val cipher = JvmAesGcmTokenCipher()
            val tokenStore = TokenStore(store, cipher)
            assertNull(tokenStore.get("any"))

            tokenStore.put("any", "recovered-token")
            assertEquals("recovered-token", tokenStore.get("any"))
            assertFailsWith<IllegalArgumentException> { tokenStore.put("any", "bad token with space") }
        }

        val throwingStore = FailingReadDataStore(IOException("disk read failed"))
        val tokenStore = TokenStore(throwingStore, JvmAesGcmTokenCipher())
        assertFailsWith<IOException> { tokenStore.get("cam-1") }

        val unexpectedStore = FailingReadDataStore(IllegalStateException("unexpected failure"))
        assertFailsWith<IllegalStateException> {
            TokenStore(unexpectedStore, JvmAesGcmTokenCipher()).get("cam-1")
        }

        // TokenStore.get must return null and skip migration when cipher.decrypt yields an invalid token,
        // and must propagate non-IOException errors thrown by cipher.decrypt.
        withTempDataStore("tokens-decrypted-invalid") { store, _ ->
            store.edit { prefs ->
                prefs[stringPreferencesKey("token:bad-decrypted")] = "stored-raw"
                prefs[stringPreferencesKey("token:boom")] = "stored-boom"
            }
            var encryptCalled = false
            val invalidTokenCipher = object : TokenCipher {
                override fun encrypt(plaintext: String): String {
                    encryptCalled = true
                    return plaintext
                }

                override fun decrypt(stored: String): DecryptResult = when (stored) {
                    "stored-boom" -> throw IllegalStateException("cipher bug")
                    else -> DecryptResult.Decrypted("invalid token with space", needsMigration = true)
                }
            }
            val guardedStore = TokenStore(store, invalidTokenCipher)
            assertNull(guardedStore.get("bad-decrypted"))
            assertFalse(encryptCalled, "invalid decrypted token must not trigger migration")
            assertFailsWith<IllegalStateException> { guardedStore.get("boom") }
        }

        val securityErrorCipher = object : TokenCipher {
            override fun encrypt(plaintext: String): String = throw GeneralSecurityException("keystore locked")
            override fun decrypt(stored: String): DecryptResult = DecryptResult.Invalid
        }
        val providerErrorCipher = object : TokenCipher {
            override fun encrypt(plaintext: String): String = throw ProviderException("KeyMint failure")
            override fun decrypt(stored: String): DecryptResult = DecryptResult.Invalid
        }
        withTempDataStore("tokens-cipher-err") { store, _ ->
            val securityFailure = assertFailsWith<IOException> {
                TokenStore(store, securityErrorCipher).put("cam-1", "valid-token")
            }
            assertTrue(
                generateSequence<Throwable>(securityFailure) { it.cause }.any { it is GeneralSecurityException },
                "expected GeneralSecurityException in cause chain",
            )

            val providerFailure = assertFailsWith<IOException> {
                TokenStore(store, providerErrorCipher).put("cam-1", "valid-token")
            }
            assertTrue(
                generateSequence<Throwable>(providerFailure) { it.cause }.any { it is ProviderException },
                "expected ProviderException in cause chain",
            )
        }
    }

    @Test
    fun androidKeyStoreTokenCipherV1FramingRoundTripsAndEnforcesGcmBounds() {
        val iv = ByteArray(AndroidKeyStoreTokenCipher.GCM_IV_BYTES) { (it + 1).toByte() }
        val minTagCiphertext = ByteArray(AndroidKeyStoreTokenCipher.GCM_TAG_BYTES) { (it + 10).toByte() }
        val encodedMin = AndroidKeyStoreTokenCipher.encodeV1(iv, minTagCiphertext)
        assertTrue(encodedMin.startsWith("v1:"))

        val (decodedMinIv, decodedMinCiphertext) = assertNotNull(AndroidKeyStoreTokenCipher.decodeV1(encodedMin))
        assertTrue(iv.contentEquals(decodedMinIv))
        assertTrue(minTagCiphertext.contentEquals(decodedMinCiphertext))

        val largerCiphertext = ByteArray(AndroidKeyStoreTokenCipher.GCM_TAG_BYTES + 5) { (it + 20).toByte() }
        val encodedLarger = AndroidKeyStoreTokenCipher.encodeV1(iv, largerCiphertext)
        val (decodedIv, decodedCiphertext) = assertNotNull(AndroidKeyStoreTokenCipher.decodeV1(encodedLarger))
        assertTrue(iv.contentEquals(decodedIv))
        assertTrue(largerCiphertext.contentEquals(decodedCiphertext))

        // Reject IVs != 12 bytes and ciphertexts < 16 bytes (GCM authentication tag length).
        assertNull(AndroidKeyStoreTokenCipher.decodeV1(AndroidKeyStoreTokenCipher.encodeV1(ByteArray(11), minTagCiphertext)))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1(AndroidKeyStoreTokenCipher.encodeV1(ByteArray(13), minTagCiphertext)))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1(AndroidKeyStoreTokenCipher.encodeV1(iv, ByteArray(15))))

        assertNull(AndroidKeyStoreTokenCipher.decodeV1("plain-token"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:onlyonepart"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1::abcd"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:abcd:"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:a:b:c"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:!!!:@@@"))

        val cipher = AndroidKeyStoreTokenCipher()
        assertEquals(
            DecryptResult.Decrypted("legacy-valid-token", needsMigration = true),
            cipher.decrypt("legacy-valid-token"),
        )
        assertEquals(DecryptResult.Invalid, cipher.decrypt(""))
        assertEquals(DecryptResult.Invalid, cipher.decrypt("bad token with space"))
        assertEquals(DecryptResult.Invalid, cipher.decrypt("x".repeat(513)))
        assertEquals(DecryptResult.Invalid, cipher.decrypt("v1:"))
        assertEquals(DecryptResult.Invalid, cipher.decrypt("v1:invalid"))
        assertEquals(DecryptResult.Invalid, cipher.decrypt("v1:a:b:c"))
        assertEquals(DecryptResult.Invalid, cipher.decrypt("v1:!!!:@@@"))
        assertEquals(DecryptResult.Invalid, cipher.decrypt("v1:AAAA:BBBB"))
    }

    @Test
    fun savedCamerasProvidesSortedDeduplicatedSsotAndFiltersMalformedEntries() = runTest {
        withTempDataStore("cameras") { store, _ ->
            val saved = SavedCameras(store)
            assertEquals(emptyList(), saved.addresses.first())

            saved.add("192.168.1.20", 80)
            saved.add("10.0.0.5", 8080)
            saved.add("10.0.0.5", 80)
            saved.add("192.168.1.20", 80) // duplicate

            assertEquals(
                listOf("10.0.0.5" to 80, "10.0.0.5" to 8080, "192.168.1.20" to 80),
                saved.addresses.first(),
            )

            // Inject malformed entries directly alongside valid ones.
            store.edit { prefs ->
                val manual = stringSetPreferencesKey("manual")
                prefs[manual] = prefs[manual].orEmpty() + setOf(
                    "not-an-ip",
                    "10.0.0.1:0",
                    "01.2.3.4:80",
                    "10.0.0.1:99999",
                    "192.168.1.30:8081",
                )
            }
            assertEquals(
                listOf(
                    "10.0.0.5" to 80,
                    "10.0.0.5" to 8080,
                    "192.168.1.20" to 80,
                    "192.168.1.30" to 8081,
                ),
                saved.addresses.first(),
            )

            saved.remove("10.0.0.5", 8080)
            assertEquals(
                listOf("10.0.0.5" to 80, "192.168.1.20" to 80, "192.168.1.30" to 8081),
                saved.addresses.first(),
            )
        }
    }

    @Test
    fun savedCamerasValidatesAddedAddressesAndRemovesBareIpv4Entries() = runTest {
        withTempDataStore("cameras-validation") { store, _ ->
            val saved = SavedCameras(store)

            assertFailsWith<IllegalArgumentException> { saved.add("not-an-ip", 80) }
            assertFailsWith<IllegalArgumentException> { saved.add("01.2.3.4", 80) }
            assertFailsWith<IllegalArgumentException> { saved.add(" 192.168.1.10", 80) }
            assertFailsWith<IllegalArgumentException> { saved.add("192.168.1.10", 0) }
            assertFailsWith<IllegalArgumentException> { saved.add("192.168.1.10", 65536) }
            assertFailsWith<IllegalArgumentException> { saved.add("192.168.1.10", -1) }

            val manualKey = stringSetPreferencesKey("manual")
            store.edit { prefs ->
                prefs[manualKey] = setOf(
                    "192.168.1.10",
                    "192.168.1.10:80",
                    "192.168.1.10:8080",
                    "10.0.0.5:80",
                )
            }
            assertEquals(
                listOf("10.0.0.5" to 80, "192.168.1.10" to 80, "192.168.1.10" to 8080),
                saved.addresses.first(),
            )

            saved.remove("192.168.1.10", 80)
            assertEquals(
                listOf("10.0.0.5" to 80, "192.168.1.10" to 8080),
                saved.addresses.first(),
            )
            assertEquals(
                setOf("192.168.1.10:8080", "10.0.0.5:80"),
                store.data.first()[manualKey],
            )
        }
    }

    @Test
    fun savedCamerasRecoversFromCorruptFileAndPropagatesReadErrors() = runTest {
        withTempDataStore(
            fileName = "cameras-corrupt",
            preSeedCorruptBytes = byteArrayOf(0x05, 0xFE.toByte(), 0xAA.toByte(), 0x01),
        ) { store, _ ->
            val saved = SavedCameras(store)
            assertEquals(emptyList(), saved.addresses.first())

            saved.add("192.168.1.50", 80)
            assertEquals(listOf("192.168.1.50" to 80), saved.addresses.first())
        }

        val ioFailingSaved = SavedCameras(FailingReadDataStore(IOException("storage offline")))
        assertFailsWith<IOException> { ioFailingSaved.addresses.first() }

        val unexpectedFailingSaved = SavedCameras(FailingReadDataStore(IllegalStateException("bug")))
        assertFailsWith<IllegalStateException> { unexpectedFailingSaved.addresses.first() }
    }
}

private class JvmAesGcmTokenCipher : TokenCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val rng = SecureRandom()

    override fun encrypt(plaintext: String): String {
        val iv = ByteArray(AndroidKeyStoreTokenCipher.GCM_IV_BYTES).also(rng::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return AndroidKeyStoreTokenCipher.encodeV1(iv, ciphertext)
    }

    override fun decrypt(stored: String): DecryptResult {
        if (!stored.startsWith("v1:")) {
            return if (isValidApiToken(stored)) {
                DecryptResult.Decrypted(stored, needsMigration = true)
            } else {
                DecryptResult.Invalid
            }
        }
        val (iv, ciphertext) = AndroidKeyStoreTokenCipher.decodeV1(stored) ?: return DecryptResult.Invalid
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            val plaintext = cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
            if (isValidApiToken(plaintext)) {
                DecryptResult.Decrypted(plaintext, needsMigration = false)
            } else {
                DecryptResult.Invalid
            }
        } catch (_: GeneralSecurityException) {
            DecryptResult.Invalid
        }
    }
}

private class FailingReadDataStore(private val error: Throwable) : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw error }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        throw error
    }
}
