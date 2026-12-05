package dev.camx.remote

import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Beacon
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegistryTest {
    private fun beacon(id: String, host: String = "192.168.1.5") = Beacon(id, "cam-$id", "CAMX Mini", "fw", host, 80)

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
    fun manualDevicesNeverExpire() {
        val registry = DeviceRegistry()
        registry.addManual("10.0.0.7", 80)
        registry.expire(nowMs = 1_000_000)
        assertEquals("http://10.0.0.7", registry.devices.value.single().baseUrl)
    }

    @Test
    fun parsesManualAddresses() {
        assertEquals("192.168.0.20" to 80, parseManualAddress(" 192.168.0.20 "))
        assertEquals("10.0.0.1" to 8080, parseManualAddress("10.0.0.1:8080"))
        assertNull(parseManualAddress("10.0.0"))
        assertNull(parseManualAddress("10.0.0.256"))
        assertNull(parseManualAddress("10.0.0.1:0"))
        assertNull(parseManualAddress("camx.local"))
    }
}
