package dev.camx.remote.app

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.SecureRandom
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
    fun tokenStoreSupportsLegacyPlaintextMigrationAndUndecryptableFallback() = runTest {
        withTempDataStore("tokens-migration") { store, _ ->
            val cipher = JvmAesGcmTokenCipher()
            val tokenStore = TokenStore(store, cipher)

            // Seed legacy unprefixed plaintext entries directly in DataStore.
            store.edit { prefs ->
                prefs[stringPreferencesKey("token:legacy-ok")] = "legacy_valid_token"
                prefs[stringPreferencesKey("token:legacy-bad")] = "has space invalid"
                prefs[stringPreferencesKey("token:corrupt-v1")] = "v1:AAAA:BBBB"
            }

            assertEquals("legacy_valid_token", tokenStore.get("legacy-ok"))
            assertNull(tokenStore.get("legacy-bad"))
            assertNull(tokenStore.get("corrupt-v1"))

            // Re-saving overwrites legacy entry with encrypted v1 payload.
            tokenStore.put("legacy-ok", "migrated_token")
            val reEncrypted = assertNotNull(store.data.first()[stringPreferencesKey("token:legacy-ok")])
            assertTrue(reEncrypted.startsWith("v1:"))
            assertEquals("migrated_token", tokenStore.get("legacy-ok"))

            // A different key (simulating key rotation / invalidation) yields null rather than crashing.
            val rotatedStore = TokenStore(store, JvmAesGcmTokenCipher())
            assertNull(rotatedStore.get("legacy-ok"))
        }
    }

    @Test
    fun tokenStoreValidatesTokensWrapsCipherErrorsAndRecoversFromCorruptionAndIoErrors() = runTest {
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
        assertNull(tokenStore.get("cam-1"))

        val failingCipher = object : TokenCipher {
            override fun encrypt(plaintext: String): String = throw GeneralSecurityException("keystore locked")
            override fun decrypt(stored: String): String? = null
        }
        withTempDataStore("tokens-cipher-err") { store, _ ->
            val storeWithBadCipher = TokenStore(store, failingCipher)
            assertFailsWith<IOException> { storeWithBadCipher.put("cam-1", "valid-token") }
        }
    }

    @Test
    fun androidKeyStoreTokenCipherV1FramingRoundTripsAndRejectsMalformedInput() {
        val iv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val ciphertext = byteArrayOf(10, 20, 30, 40, 50)
        val encoded = AndroidKeyStoreTokenCipher.encodeV1(iv, ciphertext)
        assertTrue(encoded.startsWith("v1:"))

        val (decodedIv, decodedCiphertext) = assertNotNull(AndroidKeyStoreTokenCipher.decodeV1(encoded))
        assertTrue(iv.contentEquals(decodedIv))
        assertTrue(ciphertext.contentEquals(decodedCiphertext))

        assertNull(AndroidKeyStoreTokenCipher.decodeV1("plain-token"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:onlyonepart"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1::abcd"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:abcd:"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:a:b:c"))
        assertNull(AndroidKeyStoreTokenCipher.decodeV1("v1:!!!:@@@"))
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
    fun savedCamerasRecoversFromCorruptFileAndIoException() = runTest {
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
        assertEquals(emptyList(), ioFailingSaved.addresses.first())

        val unexpectedFailingSaved = SavedCameras(FailingReadDataStore(IllegalStateException("bug")))
        assertFailsWith<IllegalStateException> { unexpectedFailingSaved.addresses.first() }
    }
}

private class JvmAesGcmTokenCipher : TokenCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val rng = SecureRandom()

    override fun encrypt(plaintext: String): String {
        val iv = ByteArray(12).also(rng::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return AndroidKeyStoreTokenCipher.encodeV1(iv, ciphertext)
    }

    override fun decrypt(stored: String): String? {
        if (!stored.startsWith("v1:")) return stored
        val (iv, ciphertext) = AndroidKeyStoreTokenCipher.decodeV1(stored) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        }
    }
}

private class FailingReadDataStore(private val error: Throwable) : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw error }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        throw error
    }
}
