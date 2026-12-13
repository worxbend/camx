package dev.camx.remote

import dev.camx.remote.discovery.DEFAULT_HTTP_PORT
import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.MAX_DISCOVERED_DEVICES
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Beacon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun handlesConcurrentUpdatesConsistently() = runTest {
        val registry = DeviceRegistry()
        coroutineScope {
            repeat(8) { worker ->
                launch(Dispatchers.Default) {
                    repeat(25) { i ->
                        val id = ((worker * 100 + i) % 32).toString(16).padStart(12, '0')
                        registry.onBeacon(beacon(id), nowMs = (i + 1).toLong())
                        if (i % 5 == 0) registry.expire(nowMs = 10L)
                    }
                }
            }
        }
        val snapshot = registry.devices.first()
        assertEquals(registry.devices.value, snapshot)
        assertTrue(snapshot.size <= MAX_DISCOVERED_DEVICES)
    }
}
