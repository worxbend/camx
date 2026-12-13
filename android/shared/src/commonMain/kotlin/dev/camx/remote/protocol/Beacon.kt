package dev.camx.remote.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

const val BEACON_PORT = 47800
const val BEACON_MAX_BYTES = 256
val VALID_PORT_RANGE = 1..65535

private const val MAX_IPV6_LITERAL_LENGTH = 39
private const val IPV6_GROUP_COUNT = 8
private const val IPV6_GROUP_MAX_DIGITS = 4

private val beaconId = Regex("[0-9a-f]{12}")

/** One UDP discovery beacon. The host is the datagram source address. */
data class Beacon(
    val id: String,
    val name: String,
    val model: String,
    val firmware: String,
    val host: String,
    val httpPort: Int,
) {
    init {
        require(beaconId.matches(id)) { "beacon id must be 12 lowercase hex digits" }
        require(name.isNotBlank() && name.isBoundedPrintableAscii()) {
            "beacon name must be non-blank printable ASCII up to $MAX_WIRE_TEXT_LENGTH chars"
        }
        require(model.isNotBlank() && model.isBoundedPrintableAscii()) {
            "beacon model must be non-blank printable ASCII up to $MAX_WIRE_TEXT_LENGTH chars"
        }
        require(firmware.isBoundedPrintableAscii()) {
            "beacon firmware must be printable ASCII up to $MAX_WIRE_TEXT_LENGTH chars"
        }
        require(isValidSourceHost(host)) { "beacon host must be a valid IPv4 or bracketless IPv6 address" }
        require(httpPort in VALID_PORT_RANGE) { "beacon httpPort out of range" }
    }
}

/** Returns null for anything that is not a camx==1 API v1 beacon object under 256 bytes. */
fun parseBeacon(payload: ByteArray, sourceHost: String): Beacon? {
    if (!isValidSourceHost(sourceHost)) return null
    if (payload.isEmpty() || payload.size > BEACON_MAX_BYTES) return null
    if (payload.any { it < 0 }) return null // ASCII only
    val element = try {
        stateJson.parseToJsonElement(payload.decodeToString())
    } catch (_: SerializationException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    val obj = element as? JsonObject ?: return null
    if (obj.intField("camx") != 1) return null
    if ("api" in obj && obj.intField("api") != 1) return null
    val id = obj.stringField("id")?.takeIf { beaconId.matches(it) } ?: return null
    val port = obj.intField("http")?.takeIf { it in VALID_PORT_RANGE } ?: return null
    val name = obj.optionalPrintableAscii("name", default = "CAMX") ?: return null
    val model = obj.optionalPrintableAscii("model", default = "CAMX") ?: return null
    val firmware = obj.optionalPrintableAscii("fw", default = "") ?: return null
    return Beacon(
        id = id,
        name = name,
        model = model,
        firmware = firmware,
        host = sourceHost,
        httpPort = port,
    )
}

private fun JsonObject.stringField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.intField(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private fun JsonObject.optionalPrintableAscii(key: String, default: String): String? {
    if (key !in this) return default
    val text = stringField(key) ?: return null
    if (!text.isBoundedPrintableAscii()) return null
    return if (text.isBlank()) default else text
}

private fun isValidSourceHost(host: String): Boolean =
    isValidIpv4(host) || isValidBracketlessIpv6(host)

internal fun isValidIpv4(host: String): Boolean {
    val octets = host.split('.')
    if (octets.size != 4) return false
    return octets.all(::isValidIpv4Octet)
}

internal fun isValidBracketlessIpv6(host: String): Boolean {
    if (host.length !in 2..MAX_IPV6_LITERAL_LENGTH || ':' !in host) return false
    if (!host.all { it.isAsciiHexDigit() || it == ':' }) return false
    val compressed = host.split("::")
    return when (compressed.size) {
        1 -> {
            val groups = host.split(':')
            groups.size == IPV6_GROUP_COUNT && groups.all(::isValidIpv6Group)
        }
        2 -> {
            val left = if (compressed[0].isEmpty()) emptyList() else compressed[0].split(':')
            val right = if (compressed[1].isEmpty()) emptyList() else compressed[1].split(':')
            left.size + right.size < IPV6_GROUP_COUNT &&
                left.all(::isValidIpv6Group) &&
                right.all(::isValidIpv6Group)
        }
        else -> false
    }
}

internal fun parsePort(raw: String): Int? {
    if (raw.isEmpty() || raw.length > 5 || raw[0] == '0') return null
    if (!raw.all { it in '0'..'9' }) return null
    return raw.toInt().takeIf { it in VALID_PORT_RANGE }
}

private fun isValidIpv4Octet(octet: String): Boolean {
    if (octet.isEmpty() || octet.length > 3) return false
    if (octet.length > 1 && octet[0] == '0') return false
    if (!octet.all { it in '0'..'9' }) return false
    return octet.toInt() <= 255
}

private fun isValidIpv6Group(group: String): Boolean =
    group.length in 1..IPV6_GROUP_MAX_DIGITS

private fun Char.isAsciiHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
