package dev.camx.remote.discovery

import dev.camx.remote.protocol.Beacon
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val BEACON_EXPIRY_MS = 5_000L

/** A camera the user can connect to. [key] also keys its stored token. */
data class FoundDevice(
    val key: String,
    val name: String,
    val host: String,
    val port: Int,
    val firmware: String,
    val lastSeenMs: Long?,
) {
    val isManual: Boolean get() = lastSeenMs == null
    val baseUrl: String get() = if (port == 80) "http://$host" else "http://$host:$port"
}

/** Beacon-discovered devices expire after [expiryMs] of silence; manual entries stay. */
class DeviceRegistry(private val expiryMs: Long = BEACON_EXPIRY_MS) {
    private val seen = LinkedHashMap<String, FoundDevice>()
    private val manual = LinkedHashMap<String, FoundDevice>()
    private val _devices = MutableStateFlow<List<FoundDevice>>(emptyList())
    val devices: StateFlow<List<FoundDevice>> = _devices.asStateFlow()

    fun onBeacon(beacon: Beacon, nowMs: Long) {
        seen[beacon.id] = FoundDevice(beacon.id, beacon.name, beacon.host, beacon.httpPort, beacon.firmware, nowMs)
        publish()
    }

    fun addManual(host: String, port: Int): FoundDevice {
        val device = FoundDevice("ip:$host:$port", host, host, port, "", lastSeenMs = null)
        manual[device.key] = device
        publish()
        return device
    }

    fun removeManual(key: String) {
        if (manual.remove(key) != null) publish()
    }

    fun expire(nowMs: Long) {
        if (seen.values.removeAll { nowMs - (it.lastSeenMs ?: nowMs) >= expiryMs }) publish()
    }

    private fun publish() {
        _devices.value = seen.values.sortedBy { it.name } + manual.values
    }
}

/** Parses "a.b.c.d" or "a.b.c.d:port" (IPv4 only); null if malformed. */
fun parseManualAddress(input: String): Pair<String, Int>? {
    val parts = input.trim().split(':')
    if (parts.size > 2) return null
    val octets = parts[0].split('.')
    if (octets.size != 4 || octets.any { o -> o.isEmpty() || o.length > 3 || o.any { !it.isDigit() } || o.toInt() > 255 }) {
        return null
    }
    val port = if (parts.size == 2) parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null else 80
    return parts[0] to port
}
