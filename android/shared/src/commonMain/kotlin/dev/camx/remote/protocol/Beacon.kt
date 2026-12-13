package dev.camx.remote.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

const val BEACON_PORT = 47800
const val BEACON_MAX_BYTES = 256
val VALID_PORT_RANGE = 1..65535

private const val BEACON_TEXT_MAX = 64

/** One UDP discovery beacon. The host is the datagram source address. */
data class Beacon(
    val id: String,
    val name: String,
    val model: String,
    val firmware: String,
    val host: String,
    val httpPort: Int,
)

private val beaconId = Regex("[0-9a-f]{12}")

/** Returns null for anything that is not a camx==1 API v1 beacon object under 256 bytes. */
fun parseBeacon(payload: ByteArray, sourceHost: String): Beacon? {
    if (sourceHost.isBlank()) return null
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
    return text.takeIf { it.length <= BEACON_TEXT_MAX && it.all { ch -> ch in ' '..'~' } }
}
