package dev.camx.remote

import dev.camx.remote.discovery.DEFAULT_HTTP_PORT
import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.MAX_DISCOVERED_DEVICES
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Beacon
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CONCURRENCY_ROUNDS = 100
private const val CONCURRENT_WORKERS = 8

class RegistryTest {
    private fun beacon(
        id: String,
        host: String = "192.168.1.5",
        name: String = "cam-$id",
    ) = Beacon(id, name, "CAMX Mini", "fw", host, 80)

    @Test
    fun expiresAfterFiveSecondsOfSilence() {
        val registry = DeviceRegistry()
        registry.onBeacon(beacon("a1b2c3d4e5f6"), nowMs = 0)
        registry.expire(nowMs = 4_999)
        assertEquals(1, registry.devices.value.size)
        registry.expire(nowMs = 5_000)
        assertTrue(registry.devices.value.isEmpty())
    }

    @Test
    fun selectivelyExpiresOnlyStaleBeaconsAndKeepsFreshAndManual() {
        val registry = DeviceRegistry()
        registry.onBeacon(beacon("000000000001", name = "old"), nowMs = 0)
        registry.onBeacon(beacon("000000000002", name = "fresh"), nowMs = 3_000)
        registry.addManual("10.0.0.9", 8080)

        registry.expire(nowMs = 5_500)
        assertEquals(listOf("000000000002", "ip:10.0.0.9:8080"), registry.devices.value.map { it.key })
    }

    @Test
    fun aNewBeaconRefreshesAndUpdatesTheDevice() {
        val registry = DeviceRegistry()
        registry.onBeacon(beacon("a1b2c3d4e5f6"), nowMs = 0)
        registry.onBeacon(beacon("a1b2c3d4e5f6", host = "192.168.1.6"), nowMs = 4_000)
        registry.expire(nowMs = 8_000)
        val device = registry.devices.value.single()
        assertEquals("192.168.1.6", device.host)
        assertEquals(4_000, device.lastSeenMs)
    }

    @Test
    fun sortsDiscoveredAlphabeticallyBeforeManualAndDeduplicatesOrRemovesManual() {
        val registry = DeviceRegistry()
        val firstManual = registry.addManual("10.0.0.20", 80)
        registry.addManual("10.0.0.10", 8080)
        registry.addManual("10.0.0.20", 80) // duplicate should not add second entry
        registry.onBeacon(beacon("000000000002", name = "studio-z"), nowMs = 100)
        registry.onBeacon(beacon("000000000001", name = "studio-a"), nowMs = 100)

        assertEquals(
            listOf("studio-a", "studio-z", "10.0.0.20", "10.0.0.10"),
            registry.devices.value.map { it.name },
        )

        registry.removeManual("ip:does-not-exist:80")
        registry.removeManual("000000000001") // discovered key must not be removed by removeManual
        assertEquals(4, registry.devices.value.size)

        registry.removeManual(firstManual.key)
        assertEquals(
            listOf("studio-a", "studio-z", "10.0.0.10"),
            registry.devices.value.map { it.name },
        )
    }

    @Test
    fun manualDevicesNeverExpire() {
        val registry = DeviceRegistry()
        registry.addManual("10.0.0.7", 80)
        registry.expire(nowMs = 1_000_000)
        assertEquals("http://10.0.0.7", registry.devices.value.single().baseUrl)
    }

    @Test
    fun parsesManualAddresses() {
        assertEquals(80, DEFAULT_HTTP_PORT)
        assertEquals("192.168.0.20" to 80, parseManualAddress(" 192.168.0.20 "))
        assertEquals("0.0.0.0" to 1, parseManualAddress("0.0.0.0:1"))
        assertEquals("255.255.255.255" to 65535, parseManualAddress("255.255.255.255:65535"))
        assertEquals("10.0.0.1" to 8080, parseManualAddress("10.0.0.1:8080"))
        assertNull(parseManualAddress(""))
        assertNull(parseManualAddress("   "))
        assertNull(parseManualAddress("10.0.0"))
        assertNull(parseManualAddress("10.0.0.256"))
        assertNull(parseManualAddress("10.0.0.1:"))
        assertNull(parseManualAddress("10.0.0.1:80:90"))
        assertNull(parseManualAddress("10.0.0.1:0"))
        assertNull(parseManualAddress("10.0.0.1:65536"))
        assertNull(parseManualAddress("camx.local"))
        assertNull(parseManualAddress("01.0.0.1"))
        assertNull(parseManualAddress("10.00.0.1"))
        assertNull(parseManualAddress("10.0.0.01"))
        assertNull(parseManualAddress("10.0.0.1:080"))
        assertNull(parseManualAddress("10.0.0.1:+80"))
        assertNull(parseManualAddress("10.0.0.1:-80"))
        assertNull(parseManualAddress("١٩٢.١٦٨.١.١"))
        assertNull(parseManualAddress("10.0.0.1:٨٠"))
    }

    @Test
    fun bracketsIpv6LiteralsInBaseUrlWithoutChangingIpv4() {
        assertEquals("http://192.168.1.40", FoundDevice("k", "c", "192.168.1.40", 80, "", null).baseUrl)
        assertEquals("http://192.168.1.40:8080", FoundDevice("k", "c", "192.168.1.40", 8080, "", null).baseUrl)
        assertEquals("http://[fe80::1]", FoundDevice("k", "c", "fe80::1", 80, "", null).baseUrl)
        assertEquals("http://[fe80::1]:8080", FoundDevice("k", "c", "fe80::1", 8080, "", null).baseUrl)
        assertEquals("http://[::1]:8080", FoundDevice("k", "c", "[::1]", 8080, "", null).baseUrl)
    }

    @Test
    fun evictsStalestBeaconAtCapacityAndPreservesUpdatesToKnownDevices() {
        val registry = DeviceRegistry()
        fun id(n: Int) = n.toString(16).padStart(12, '0')
        for (i in 0 until MAX_DISCOVERED_DEVICES) {
            registry.onBeacon(beacon(id(i)), nowMs = (i + 1) * 10L)
        }
        assertEquals(MAX_DISCOVERED_DEVICES, registry.devices.value.size)

        // Updating an existing device at capacity does not evict any entry.
        registry.onBeacon(beacon(id(0), host = "192.168.1.99"), nowMs = 10_000L)
        assertEquals(MAX_DISCOVERED_DEVICES, registry.devices.value.size)
        assertTrue(registry.devices.value.any { it.key == id(0) && it.host == "192.168.1.99" })

        // A new unknown beacon evicts the stalest entry (now id(1) at t=20).
        registry.onBeacon(beacon(id(MAX_DISCOVERED_DEVICES)), nowMs = 10_001L)
        val keys = registry.devices.value.map { it.key }.toSet()
        assertEquals(MAX_DISCOVERED_DEVICES, keys.size)
        assertFalse(id(1) in keys)
        assertTrue(id(0) in keys)
        assertTrue(id(MAX_DISCOVERED_DEVICES) in keys)
    }

    @Test
    fun concurrentBeaconsAndManualAddsAreNeverLost() = runTest {
        // Exactly MAX_DISCOVERED_DEVICES distinct ids, so no eviction: every interleaving ends in the same set.
        val ids = List(MAX_DISCOVERED_DEVICES) { it.toString(16).padStart(12, '0') }
        val chunks = ids.chunked(MAX_DISCOVERED_DEVICES / CONCURRENT_WORKERS)
        repeat(CONCURRENCY_ROUNDS) { round ->
            val registry = DeviceRegistry()
            val start = CompletableDeferred<Unit>()
            coroutineScope {
                chunks.forEachIndexed { worker, chunk ->
                    launch(Dispatchers.Default) {
                        start.await()
                        chunk.forEach { registry.onBeacon(beacon(it), nowMs = 1L) }
                        registry.addManual("10.0.0.${worker + 1}", DEFAULT_HTTP_PORT)
                    }
                }
                start.complete(Unit)
            }
            val keys = registry.devices.value.map { it.key }
            assertEquals(ids, keys.take(ids.size), "round $round: discovered devices lost or misordered")
            assertEquals(
                chunks.indices.map { "ip:10.0.0.${it + 1}:$DEFAULT_HTTP_PORT" }.toSet(),
                keys.drop(ids.size).toSet(),
                "round $round: manual devices lost",
            )
        }
    }

    @Test
    fun expiryRacingFreshBeaconsDropsExactlyTheSilentDevices() = runTest {
        val silent = List(MAX_DISCOVERED_DEVICES / 2) { "a" + it.toString(16).padStart(11, '0') }
        val fresh = List(MAX_DISCOVERED_DEVICES / 2) { "b" + it.toString(16).padStart(11, '0') }
        repeat(CONCURRENCY_ROUNDS) { round ->
            val registry = DeviceRegistry(expiryMs = 5_000L)
            silent.forEach { registry.onBeacon(beacon(it), nowMs = 0L) }
            val start = CompletableDeferred<Unit>()
            coroutineScope {
                fresh.chunked(fresh.size / CONCURRENT_WORKERS).forEach { chunk ->
                    launch(Dispatchers.Default) {
                        start.await()
                        chunk.forEach { registry.onBeacon(beacon(it), nowMs = 5_000L) }
                    }
                }
                launch(Dispatchers.Default) {
                    start.await()
                    repeat(fresh.size) { registry.expire(nowMs = 5_000L) }
                }
                start.complete(Unit)
            }
            // Silent devices are never refreshed, so any expire() removes them; fresh ones are 0 ms old.
            // A lost update would resurrect a silent device or drop a fresh one.
            assertEquals(fresh, registry.devices.value.map { it.key }, "round $round")
        }
    }

    @Test
    fun enforcesFoundDeviceAndRegistryInvariantsAndManualFactory() {
        val manual = FoundDevice.manual("10.0.0.9", 8080)
        assertEquals("ip:10.0.0.9:8080", manual.key)
        assertEquals("10.0.0.9", manual.name)
        assertEquals("10.0.0.9", manual.host)
        assertEquals(8080, manual.port)
        assertEquals("", manual.firmware)
        assertNull(manual.lastSeenMs)
        assertTrue(manual.isManual)
        assertEquals("http://10.0.0.9:8080", manual.baseUrl)

        assertFailsWith<IllegalArgumentException> { FoundDevice("", "cam", "10.0.0.1", 80, "", null) }
        assertFailsWith<IllegalArgumentException> { FoundDevice("   ", "cam", "10.0.0.1", 80, "", null) }
        assertFailsWith<IllegalArgumentException> { FoundDevice("k", "cam", "", 80, "", null) }
        assertFailsWith<IllegalArgumentException> { FoundDevice("k", "cam", "   ", 80, "", null) }
        assertFailsWith<IllegalArgumentException> { FoundDevice("k", "cam", "10.0.0.1", 0, "", null) }
        assertFailsWith<IllegalArgumentException> { FoundDevice("k", "cam", "10.0.0.1", 65536, "", null) }
        assertFailsWith<IllegalArgumentException> { FoundDevice.manual(" ", 80) }
        assertFailsWith<IllegalArgumentException> { FoundDevice.manual("10.0.0.1", 0) }
        assertFailsWith<IllegalArgumentException> { DeviceRegistry(expiryMs = 0L) }
        assertFailsWith<IllegalArgumentException> { DeviceRegistry(expiryMs = -100L) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun replaceManualUpdatesAtomicallyPreservesOrderAndDeduplicates() = runTest {
        val registry = DeviceRegistry()
        registry.onBeacon(beacon("000000000001", name = "studio"), nowMs = 100)
        registry.addManual("10.0.0.1", 80)

        val emissions = mutableListOf<List<String>>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            registry.devices.collect { list -> emissions += list.map { it.key } }
        }

        registry.replaceManual(
            listOf(
                "10.0.0.20" to 80,
                "10.0.0.10" to 8080,
                "10.0.0.20" to 80,
            ),
        )
        assertEquals(
            listOf(
                listOf("000000000001", "ip:10.0.0.1:80"),
                listOf("000000000001", "ip:10.0.0.20:80", "ip:10.0.0.10:8080"),
            ),
            emissions,
        )

        // Invalid entry fails before mutating existing manual devices.
        assertFailsWith<IllegalArgumentException> {
            registry.replaceManual(listOf("10.0.0.30" to 80, "10.0.0.31" to 0))
        }
        assertEquals(
            listOf("000000000001", "ip:10.0.0.20:80", "ip:10.0.0.10:8080"),
            registry.devices.value.map { it.key },
        )

        registry.replaceManual(emptyList())
        assertEquals(listOf("000000000001"), registry.devices.value.map { it.key })
        collector.cancel()
    }

    @Test
    fun tieBreaksDiscoveredDevicesWithEqualNamesDeterministicallyByKey() {
        val registryA = DeviceRegistry()
        registryA.onBeacon(beacon("00000000000c", name = "CAMX"), nowMs = 100)
        registryA.onBeacon(beacon("00000000000a", name = "CAMX"), nowMs = 100)
        registryA.onBeacon(beacon("00000000000b", name = "CAMX"), nowMs = 100)

        val registryB = DeviceRegistry()
        registryB.onBeacon(beacon("00000000000b", name = "CAMX"), nowMs = 100)
        registryB.onBeacon(beacon("00000000000c", name = "CAMX"), nowMs = 100)
        registryB.onBeacon(beacon("00000000000a", name = "CAMX"), nowMs = 100)

        val expected = listOf("00000000000a", "00000000000b", "00000000000c")
        assertEquals(expected, registryA.devices.value.map { it.key })
        assertEquals(expected, registryB.devices.value.map { it.key })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun devicesFlowEmitsInitialUpdatesReplayCacheAndDeduplicatesNoOpMutations() = runTest {
        val registry = DeviceRegistry()
        assertEquals(listOf(emptyList()), registry.devices.replayCache)

        val emissions = mutableListOf<List<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            registry.devices.collect { list -> emissions += list.map { it.key } }
        }
        assertEquals(listOf(emptyList()), emissions)

        // Live beacon update emits and refreshes replayCache.
        registry.onBeacon(beacon("000000000001", name = "studio"), nowMs = 100)
        assertEquals(listOf(emptyList(), listOf("000000000001")), emissions)
        assertEquals(listOf(registry.devices.value), registry.devices.replayCache)

        // No-op expire does not emit a duplicate snapshot.
        registry.expire(nowMs = 200)
        assertEquals(2, emissions.size)

        // Adding manual emits; duplicate addManual does not.
        registry.addManual("10.0.0.5", 80)
        assertEquals(3, emissions.size)
        assertEquals(listOf("000000000001", "ip:10.0.0.5:80"), emissions.last())
        assertEquals(listOf(registry.devices.value), registry.devices.replayCache)

        registry.addManual("10.0.0.5", 80)
        assertEquals(3, emissions.size)

        // Removing unknown or discovered keys does not emit.
        registry.removeManual("ip:10.0.0.99:80")
        registry.removeManual("000000000001")
        assertEquals(3, emissions.size)

        // Idempotent replaceManual does not emit; changing set emits once.
        registry.replaceManual(listOf("10.0.0.5" to 80))
        assertEquals(3, emissions.size)

        registry.replaceManual(listOf("10.0.0.6" to 8080))
        assertEquals(4, emissions.size)
        assertEquals(listOf("000000000001", "ip:10.0.0.6:8080"), emissions.last())
        assertEquals(listOf(registry.devices.value), registry.devices.replayCache)

        // Expiring the beacon and removing the manual entry each emit once.
        registry.expire(nowMs = 6_000)
        assertEquals(5, emissions.size)
        assertEquals(listOf("ip:10.0.0.6:8080"), emissions.last())

        registry.removeManual("ip:10.0.0.6:8080")
        assertEquals(6, emissions.size)
        assertEquals(emptyList(), emissions.last())
        assertEquals(listOf(emptyList()), registry.devices.replayCache)
    }
}
