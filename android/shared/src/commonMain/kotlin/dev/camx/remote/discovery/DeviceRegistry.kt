package dev.camx.remote.discovery

import dev.camx.remote.protocol.Beacon
import dev.camx.remote.protocol.VALID_PORT_RANGE
import dev.camx.remote.protocol.isValidIpv4
import dev.camx.remote.protocol.parsePort
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

const val BEACON_EXPIRY_MS = 5_000L
const val DEFAULT_HTTP_PORT = 80
const val MAX_DISCOVERED_DEVICES = 64

/**
 * A camera the user can connect to. [key] is the beacon id, or `ip:host:port` for a camera added by address.
 * Beacon ids are unauthenticated, so a client should not trust [key] alone to pick where a secret is sent.
 */
data class FoundDevice(
    val key: String,
    val name: String,
    val host: String,
    val port: Int,
    val firmware: String,
    val lastSeenMs: Long?,
) {
    init {
        require(key.isNotBlank()) { "device key must not be blank" }
        require(host.isNotBlank()) { "device host must not be blank" }
        require(port in VALID_PORT_RANGE) { "device port out of range" }
    }

    val isManual: Boolean get() = lastSeenMs == null
    val baseUrl: String
        get() {
            val formattedHost = if (':' in host && !host.startsWith('[')) "[$host]" else host
            return if (port == DEFAULT_HTTP_PORT) "http://$formattedHost" else "http://$formattedHost:$port"
        }

    companion object {
        fun manual(host: String, port: Int): FoundDevice =
            FoundDevice("ip:$host:$port", host, host, port, "", lastSeenMs = null)
    }
}

/**
 * Thread-safe, bounded registry of discovered and manual cameras.
 * Beacon-discovered devices expire after [expiryMs] of silence; manual entries stay.
 */
class DeviceRegistry(private val expiryMs: Long = BEACON_EXPIRY_MS) {
    init {
        require(expiryMs > 0L) { "expiryMs must be positive" }
    }
    private val snapshots = MutableStateFlow(RegistrySnapshot())
    val devices: StateFlow<List<FoundDevice>> = SnapshotDevicesFlow(snapshots)

    fun onBeacon(beacon: Beacon, nowMs: Long) {
        val entry = FoundDevice(beacon.id, beacon.name, beacon.host, beacon.httpPort, beacon.firmware, nowMs)
        snapshots.update { current ->
            val nextSeen = LinkedHashMap(current.seen)
            if (beacon.id !in nextSeen && nextSeen.size >= MAX_DISCOVERED_DEVICES) {
                val stalestKey = nextSeen.values
                    .minByOrNull { it.lastSeenMs ?: Long.MIN_VALUE }
                    ?.key
                if (stalestKey != null) nextSeen.remove(stalestKey)
            }
            nextSeen[beacon.id] = entry
            current.withSeen(nextSeen)
        }
    }

    fun addManual(host: String, port: Int): FoundDevice {
        val device = FoundDevice.manual(host, port)
        snapshots.update { current ->
            val nextManual = LinkedHashMap(current.manual)
            nextManual[device.key] = device
            current.withManual(nextManual)
        }
        return device
    }

    fun replaceManual(addresses: Iterable<Pair<String, Int>>) {
        val nextManual = LinkedHashMap<String, FoundDevice>()
        for ((host, port) in addresses) {
            val device = FoundDevice.manual(host, port)
            nextManual[device.key] = device
        }
        snapshots.update { current -> current.withManual(nextManual) }
    }

    fun removeManual(key: String) {
        snapshots.update { current ->
            if (key !in current.manual) return@update current
            val nextManual = LinkedHashMap(current.manual).apply { remove(key) }
            current.withManual(nextManual)
        }
    }

    fun expire(nowMs: Long) {
        snapshots.update { current ->
            val nextSeen = LinkedHashMap<String, FoundDevice>(current.seen.size)
            var removed = false
            for ((id, device) in current.seen) {
                val seenAt = device.lastSeenMs ?: nowMs
                if (nowMs - seenAt >= expiryMs) {
                    removed = true
                } else {
                    nextSeen[id] = device
                }
            }
            if (!removed) current else current.withSeen(nextSeen)
        }
    }

    private data class RegistrySnapshot(
        val seen: Map<String, FoundDevice> = emptyMap(),
        val manual: Map<String, FoundDevice> = emptyMap(),
        val published: List<FoundDevice> = emptyList(),
    ) {
        fun withSeen(nextSeen: Map<String, FoundDevice>): RegistrySnapshot =
            RegistrySnapshot(nextSeen, manual, publish(nextSeen, manual))

        fun withManual(nextManual: Map<String, FoundDevice>): RegistrySnapshot =
            RegistrySnapshot(seen, nextManual, publish(seen, nextManual))

        private companion object {
            fun publish(
                seen: Map<String, FoundDevice>,
                manual: Map<String, FoundDevice>,
            ): List<FoundDevice> =
                seen.values.sortedWith(compareBy<FoundDevice>({ it.name }, { it.key })) + manual.values
        }
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class SnapshotDevicesFlow(
        private val snapshots: StateFlow<RegistrySnapshot>,
    ) : StateFlow<List<FoundDevice>> {
        override val value: List<FoundDevice>
            get() = snapshots.value.published

        override val replayCache: List<List<FoundDevice>>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<List<FoundDevice>>): Nothing {
            var hasEmitted = false
            var last: List<FoundDevice>? = null
            snapshots.collect { snapshot ->
                val next = snapshot.published
                if (!hasEmitted || next != last) {
                    hasEmitted = true
                    last = next
                    collector.emit(next)
                }
            }
        }
    }
}

/** Parses "a.b.c.d" or "a.b.c.d:port" (IPv4 only); null if malformed. */
fun parseManualAddress(input: String): Pair<String, Int>? {
    val parts = input.trim().split(':')
    if (parts.size > 2) return null
    val host = parts[0]
    if (!isValidIpv4(host)) return null
    val port = if (parts.size == 2) parsePort(parts[1]) ?: return null else DEFAULT_HTTP_PORT
    return host to port
}
