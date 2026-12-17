package dev.camx.remote.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.camx.remote.discovery.FoundDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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
                corruptionHandler = resetOnCorruption,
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
            val cipher = AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend())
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
    fun tokenStoreRemovesEveryBindingOfOneCameraAndNothingElse() = runTest {
        withTempDataStore("tokens-per-device") { store, _ ->
            val tokenStore = TokenStore(store, AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend()))
            val camera = FoundDevice("a1b2c3d4e5f6", "cam", "192.168.1.40", 80, "fw", lastSeenMs = 0L)
            val otherCamera = FoundDevice("a1b2c3d4e5f7", "cam2", "192.168.1.41", 80, "fw", lastSeenMs = 0L)
            val manual = FoundDevice.manual("192.168.1.42", 8080)
            tokenStore.put(camera.tokenKey, "current-lease")
            tokenStore.put(camera.copy(host = "192.168.1.39").tokenKey, "old-lease")
            store.edit { it[stringPreferencesKey("token:a1b2c3d4e5f6")] = "legacy-plaintext" }
            tokenStore.put(otherCamera.tokenKey, "other-camera")
            tokenStore.put(manual.tokenKey, "manual")

            tokenStore.removeAllForDevice(camera.key)

            assertEquals(
                setOf("token:a1b2c3d4e5f7@192.168.1.41:80", "token:ip:192.168.1.42:8080"),
                store.data.first().asMap().keys.map { it.name }.toSet(),
                "a near-identical id and manual cameras keep their tokens",
            )
            assertEquals("other-camera", tokenStore.get(otherCamera.tokenKey))
            assertEquals("manual", tokenStore.get(manual.tokenKey))
        }
    }

    @Test
    fun tokenKeysKeepTheirStoredFormat() {
        // Changing either format orphans every saved token on upgrade (and leaves it on disk), so both are pinned.
        assertEquals("ip:192.168.1.50:8080", FoundDevice.manual("192.168.1.50", 8080).tokenKey)
        assertEquals(
            "a1b2c3d4e5f6@192.168.1.40:80",
            FoundDevice("a1b2c3d4e5f6", "cam", "192.168.1.40", 80, "fw", lastSeenMs = 0L).tokenKey,
        )
    }

    @Test
    fun tokenStoreMigratesLegacyPlaintextOnReadAndHandlesUndecryptableFallback() = runTest {
        withTempDataStore("tokens-migration") { store, file ->
            val cipher = AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend())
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
            val rotatedStore = TokenStore(store, AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend(generateAes256Key())))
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
                val delegate = AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend())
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
            val cipher = AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend())
            val tokenStore = TokenStore(store, cipher)
            assertNull(tokenStore.get("any"))

            tokenStore.put("any", "recovered-token")
            assertEquals("recovered-token", tokenStore.get("any"))
            assertFailsWith<IllegalArgumentException> { tokenStore.put("any", "bad token with space") }
        }

        val throwingStore = FailingReadDataStore(IOException("disk read failed"))
        val tokenStore = TokenStore(throwingStore, AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend()))
        assertFailsWith<IOException> { tokenStore.get("cam-1") }

        val unexpectedStore = FailingReadDataStore(IllegalStateException("unexpected failure"))
        assertFailsWith<IllegalStateException> {
            TokenStore(unexpectedStore, AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend())).get("cam-1")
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
    fun androidKeyStoreTokenCipherRoundTripsDetectsTamperingAndValidatesDecryptedPlaintext() {
        val backend = InMemoryTokenKeyBackend()
        val cipher = AndroidKeyStoreTokenCipher(backend)

        val firstEncrypted = cipher.encrypt("camera-api-token-42")
        val secondEncrypted = cipher.encrypt("camera-api-token-42")
        assertTrue(firstEncrypted.startsWith("v1:"))
        assertFalse(firstEncrypted.contains("camera-api-token-42"))
        assertNotEquals(firstEncrypted, secondEncrypted, "randomized IV should produce distinct ciphertexts")
        assertEquals(1, backend.generateCount.get(), "subsequent encryptions should reuse the existing key")
        assertEquals(
            DecryptResult.Decrypted("camera-api-token-42", needsMigration = false),
            cipher.decrypt(firstEncrypted),
        )
        assertEquals(
            DecryptResult.Decrypted("camera-api-token-42", needsMigration = false),
            cipher.decrypt(secondEncrypted),
        )

        val (iv, ciphertext) = assertNotNull(AndroidKeyStoreTokenCipher.decodeV1(firstEncrypted))
        val tamperedIv = iv.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        val tamperedCiphertext = ciphertext.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte() }
        assertEquals(DecryptResult.Invalid, cipher.decrypt(AndroidKeyStoreTokenCipher.encodeV1(tamperedIv, ciphertext)))
        assertEquals(DecryptResult.Invalid, cipher.decrypt(AndroidKeyStoreTokenCipher.encodeV1(iv, tamperedCiphertext)))

        // Encrypted plaintext that violates the API token contract must be rejected on decrypt.
        val invalidTokenPayload = cipher.encrypt("invalid token with space")
        assertEquals(DecryptResult.Invalid, cipher.decrypt(invalidTokenPayload))

        // Key rotation invalidates payloads encrypted under the old key.
        backend.currentKey = generateAes256Key()
        assertEquals(DecryptResult.Invalid, cipher.decrypt(firstEncrypted))
    }

    @Test
    fun androidKeyStoreTokenCipherRotatesInvalidatedPreExistingKeyOnceAndFailsFreshKeyWithoutRetry() {
        val preExistingCases: List<SecretKey> = listOf(
            invalidAesLengthKey(),
            providerFailingKey(),
        )
        for (brokenPreExistingKey in preExistingCases) {
            val backend = InMemoryTokenKeyBackend(initialKey = brokenPreExistingKey)
            val cipher = AndroidKeyStoreTokenCipher(backend)

            val encrypted = cipher.encrypt("rotated-token-ok")
            assertEquals(1, backend.deleteCount.get())
            assertEquals(1, backend.generateCount.get())
            assertEquals(
                DecryptResult.Decrypted("rotated-token-ok", needsMigration = false),
                cipher.decrypt(encrypted),
            )
        }

        val freshFailureCases: List<Pair<() -> SecretKey, (Throwable) -> Boolean>> = listOf(
            ::invalidAesLengthKey to { it is GeneralSecurityException },
            { providerFailingKey() } to { it is ProviderException },
        )
        for ((brokenFactory, matchesCause) in freshFailureCases) {
            val backend = InMemoryTokenKeyBackend(initialKey = null, keyFactory = brokenFactory)
            val cipher = AndroidKeyStoreTokenCipher(backend)

            val failure = assertFailsWith<IOException> { cipher.encrypt("fresh-token-fail") }
            assertTrue(
                generateSequence<Throwable>(failure) { it.cause }.any(matchesCause),
                "expected matching KeyStore exception in cause chain",
            )
            assertEquals(0, backend.deleteCount.get(), "freshly generated key failure must not delete or retry")
            assertEquals(1, backend.generateCount.get(), "freshly generated key failure must not regenerate")
        }
    }

    @Test
    fun androidKeyStoreTokenCipherRecoversWhenLoadKeyThrowsDuringEncrypt() {
        val loadFailures: List<() -> Throwable> = listOf(
            { GeneralSecurityException("corrupted keystore alias") },
            { ProviderException("KeyMint load failure") },
        )
        for (failure in loadFailures) {
            var failFirstLoad = true
            lateinit var backend: InMemoryTokenKeyBackend
            backend = InMemoryTokenKeyBackend(
                initialKey = null,
                onLoad = {
                    if (failFirstLoad) {
                        failFirstLoad = false
                        throw failure()
                    }
                    backend.currentKey
                },
            )
            val cipher = AndroidKeyStoreTokenCipher(backend)

            val encrypted = cipher.encrypt("recovered-after-load-error")
            assertEquals(1, backend.deleteCount.get(), "corrupted alias must be deleted once")
            assertEquals(1, backend.generateCount.get(), "fresh key must be generated once")
            assertEquals(
                DecryptResult.Decrypted("recovered-after-load-error", needsMigration = false),
                cipher.decrypt(encrypted),
            )
        }
    }

    @Test
    fun androidKeyStoreTokenCipherContinuesRotationWhenDeleteKeyThrows() {
        val deleteFailures: List<() -> Throwable> = listOf(
            { GeneralSecurityException("deleteEntry rejected") },
            { ProviderException("KeyMint delete failure") },
        )
        for (failure in deleteFailures) {
            // Rotation triggered by an invalidated pre-existing key.
            val recreateBackend = InMemoryTokenKeyBackend(
                initialKey = invalidAesLengthKey(),
                onDelete = { throw failure() },
            )
            val recreateCipher = AndroidKeyStoreTokenCipher(recreateBackend)
            val recreateEncrypted = recreateCipher.encrypt("rotated-despite-delete-error")
            assertEquals(1, recreateBackend.deleteCount.get())
            assertEquals(1, recreateBackend.generateCount.get())
            assertEquals(
                DecryptResult.Decrypted("rotated-despite-delete-error", needsMigration = false),
                recreateCipher.decrypt(recreateEncrypted),
            )

            // Rotation triggered by loadKey() failing in getOrCreateKey().
            var failFirstLoad = true
            lateinit var loadBackend: InMemoryTokenKeyBackend
            loadBackend = InMemoryTokenKeyBackend(
                initialKey = null,
                onLoad = {
                    if (failFirstLoad) {
                        failFirstLoad = false
                        throw GeneralSecurityException("corrupted key entry")
                    }
                    loadBackend.currentKey
                },
                onDelete = { throw failure() },
            )
            val loadCipher = AndroidKeyStoreTokenCipher(loadBackend)
            val loadEncrypted = loadCipher.encrypt("load-rotated-despite-delete-error")
            assertEquals(1, loadBackend.deleteCount.get())
            assertEquals(1, loadBackend.generateCount.get())
            assertEquals(
                DecryptResult.Decrypted("load-rotated-despite-delete-error", needsMigration = false),
                loadCipher.decrypt(loadEncrypted),
            )
        }
    }

    @Test
    fun androidKeyStoreTokenCipherSurfacesIoExceptionWhenRotatedReplacementOrGenerateKeyFails() {
        val replacementFailureCases: List<Triple<() -> SecretKey, () -> SecretKey, (Throwable) -> Boolean>> = listOf(
            Triple(::invalidAesLengthKey, ::invalidAesLengthKey) { it is GeneralSecurityException },
            Triple({ providerFailingKey() }, { providerFailingKey() }) { it is ProviderException },
        )
        for ((preExistingFactory, brokenReplacementFactory, matchesCause) in replacementFailureCases) {
            val backend = InMemoryTokenKeyBackend(
                initialKey = preExistingFactory(),
                keyFactory = brokenReplacementFactory,
            )
            val cipher = AndroidKeyStoreTokenCipher(backend)

            val failure = assertFailsWith<IOException> { cipher.encrypt("replacement-fails-encrypt") }
            assertTrue(
                generateSequence<Throwable>(failure) { it.cause }.any(matchesCause),
                "expected security cause in IOException chain",
            )
            assertEquals(1, backend.deleteCount.get(), "rotation must delete at most once")
            assertEquals(1, backend.generateCount.get(), "rotation must generate at most once")
        }

        val generateFailureCases: List<Pair<() -> Throwable, (Throwable) -> Boolean>> = listOf(
            { GeneralSecurityException("keygen denied") } to { it is GeneralSecurityException },
            { ProviderException("KeyMint keygen failed") } to { it is ProviderException },
        )
        for ((generateError, matchesCause) in generateFailureCases) {
            val backend = InMemoryTokenKeyBackend(
                initialKey = providerFailingKey(),
                onGenerate = { throw generateError() },
            )
            val cipher = AndroidKeyStoreTokenCipher(backend)

            val failure = assertFailsWith<IOException> { cipher.encrypt("generate-fails") }
            assertTrue(
                generateSequence<Throwable>(failure) { it.cause }.any(matchesCause),
                "expected generateKey security cause in IOException chain",
            )
            assertEquals(1, backend.deleteCount.get(), "failed generateKey must not retry delete")
            assertEquals(1, backend.generateCount.get(), "failed generateKey must not retry generate")
        }
    }

    @Test
    fun androidKeyStoreTokenCipherReturnsInvalidWhenExistingKeyMissingOrLoadFails() {
        val seedBackend = InMemoryTokenKeyBackend()
        val encrypted = AndroidKeyStoreTokenCipher(seedBackend).encrypt("valid-token-abc")

        val missingKeyCipher = AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend(initialKey = null))
        assertEquals(DecryptResult.Invalid, missingKeyCipher.decrypt(encrypted))

        val loadFailures: List<() -> Throwable> = listOf(
            { GeneralSecurityException("keystore locked") },
            { ProviderException("KeyMint unavailable") },
            { IOException("keystore io failure") },
        )
        for (failure in loadFailures) {
            val failingLoadBackend = InMemoryTokenKeyBackend(onLoad = { throw failure() })
            assertEquals(DecryptResult.Invalid, AndroidKeyStoreTokenCipher(failingLoadBackend).decrypt(encrypted))
        }
    }

    @Test
    fun androidKeyStoreTokenCipherConcurrentEncryptAfterInvalidationRotatesKeyOnlyOnce() {
        val bothObservedInvalidatedKey = CyclicBarrier(2)
        val invalidatedKey = providerFailingKey {
            bothObservedInvalidatedKey.await(5, TimeUnit.SECONDS)
        }
        val backend = InMemoryTokenKeyBackend(initialKey = invalidatedKey)
        val cipher = AndroidKeyStoreTokenCipher(backend)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<String> { cipher.encrypt("concurrent-token-1") }
            val second = executor.submit<String> { cipher.encrypt("concurrent-token-2") }

            val encryptedFirst = first.get(10, TimeUnit.SECONDS)
            val encryptedSecond = second.get(10, TimeUnit.SECONDS)

            assertEquals(1, backend.deleteCount.get(), "concurrent rotation must delete key alias only once")
            assertEquals(1, backend.generateCount.get(), "concurrent rotation must generate a single replacement key")
            assertEquals(
                DecryptResult.Decrypted("concurrent-token-1", needsMigration = false),
                cipher.decrypt(encryptedFirst),
            )
            assertEquals(
                DecryptResult.Decrypted("concurrent-token-2", needsMigration = false),
                cipher.decrypt(encryptedSecond),
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun decryptResultToStringRedactsPlaintextToken() {
        val secret = "super-secret-token-98765"
        val current = DecryptResult.Decrypted(secret, needsMigration = false).toString()
        val legacy = DecryptResult.Decrypted(secret, needsMigration = true).toString()

        assertEquals("Decrypted(token=[REDACTED], needsMigration=false)", current)
        assertEquals("Decrypted(token=[REDACTED], needsMigration=true)", legacy)
        assertFalse(current.contains(secret))
        assertFalse(legacy.contains(secret))
    }

    @Test
    fun tokenStoreMigrationCasPreservesConcurrentPutAndRemove() = runTest {
        val executor = Executors.newFixedThreadPool(2)
        val ioDispatcher = executor.asCoroutineDispatcher()
        try {
            withTempDataStore("tokens-cas-put") { store, _ ->
                store.edit { prefs ->
                    prefs[stringPreferencesKey("token:cam-cas")] = "legacy-token-v1"
                }
                val migrationEncryptStarted = CompletableDeferred<Unit>()
                val releaseMigration = CountDownLatch(1)
                val tokenStore = TokenStore(
                    store = store,
                    cipher = pausedMigrationCipher("legacy-token-v1", migrationEncryptStarted, releaseMigration),
                    ioDispatcher = ioDispatcher,
                )

                val readJob = async(Dispatchers.Default) { tokenStore.get("cam-cas") }
                migrationEncryptStarted.await()

                tokenStore.put("cam-cas", "fresh-token-v2")
                releaseMigration.countDown()

                assertEquals("legacy-token-v1", readJob.await())
                assertEquals("fresh-token-v2", tokenStore.get("cam-cas"))
            }

            withTempDataStore("tokens-cas-remove") { store, _ ->
                store.edit { prefs ->
                    prefs[stringPreferencesKey("token:cam-cas-rm")] = "legacy-token-v1"
                }
                val migrationEncryptStarted = CompletableDeferred<Unit>()
                val releaseMigration = CountDownLatch(1)
                val tokenStore = TokenStore(
                    store = store,
                    cipher = pausedMigrationCipher("legacy-token-v1", migrationEncryptStarted, releaseMigration),
                    ioDispatcher = ioDispatcher,
                )

                val readJob = async(Dispatchers.Default) { tokenStore.get("cam-cas-rm") }
                migrationEncryptStarted.await()

                tokenStore.remove("cam-cas-rm")
                releaseMigration.countDown()

                assertEquals("legacy-token-v1", readJob.await())
                assertNull(tokenStore.get("cam-cas-rm"))
                assertNull(store.data.first()[stringPreferencesKey("token:cam-cas-rm")])
            }
        } finally {
            ioDispatcher.close()
            executor.shutdownNow()
        }
    }

    private fun pausedMigrationCipher(
        blockedPlaintext: String,
        started: CompletableDeferred<Unit>,
        release: CountDownLatch,
    ): TokenCipher {
        val delegate = AndroidKeyStoreTokenCipher(InMemoryTokenKeyBackend())
        return object : TokenCipher {
            override fun encrypt(plaintext: String): String {
                if (plaintext == blockedPlaintext) {
                    started.complete(Unit)
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                }
                return delegate.encrypt(plaintext)
            }

            override fun decrypt(stored: String): DecryptResult = delegate.decrypt(stored)
        }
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

private class InMemoryTokenKeyBackend(
    initialKey: SecretKey? = null,
    private val onLoad: (() -> SecretKey?)? = null,
    private val onDelete: (() -> Unit)? = null,
    private val onGenerate: (() -> SecretKey)? = null,
    private val keyFactory: () -> SecretKey = ::generateAes256Key,
) : TokenKeyBackend {
    @Volatile
    var currentKey: SecretKey? = initialKey
    val deleteCount = AtomicInteger(0)
    val generateCount = AtomicInteger(0)

    override fun loadKey(): SecretKey? = if (onLoad != null) onLoad.invoke() else currentKey

    override fun deleteKey() {
        deleteCount.incrementAndGet()
        onDelete?.invoke()
        currentKey = null
    }

    override fun generateKey(): SecretKey {
        generateCount.incrementAndGet()
        val generated = onGenerate?.invoke() ?: keyFactory()
        currentKey = generated
        return generated
    }
}

private fun generateAes256Key(): SecretKey =
    KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

private fun invalidAesLengthKey(): SecretKey =
    SecretKeySpec(ByteArray(7) { 1 }, "AES")

private fun providerFailingKey(
    beforeThrow: () -> Unit = {},
): SecretKey = object : SecretKey {
    override fun getAlgorithm(): String = "AES"
    override fun getFormat(): String = "RAW"
    override fun getEncoded(): ByteArray {
        beforeThrow()
        throw ProviderException("KeyMint invalidated")
    }
}

private class FailingReadDataStore(private val error: Throwable) : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow { throw error }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        throw error
    }
}
