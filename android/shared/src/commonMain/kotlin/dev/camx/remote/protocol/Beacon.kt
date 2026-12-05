package dev.camx.remote.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

const val BEACON_PORT = 47800
const val BEACON_MAX_BYTES = 256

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

/** Returns null for anything that is not a camx==1 beacon object under 256 bytes. */
fun parseBeacon(payload: ByteArray, sourceHost: String): Beacon? {
    if (payload.isEmpty() || payload.size > BEACON_MAX_BYTES) return null
    if (payload.any { it < 0 }) return null // ASCII only
    val obj = runCatching { stateJson.parseToJsonElement(payload.decodeToString()) }.getOrNull() as? JsonObject
        ?: return null
    fun text(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    fun int(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    if (int("camx") != 1) return null
    val id = text("id")?.takeIf { beaconId.matches(it) } ?: return null
    val port = int("http")?.takeIf { it in 1..65535 } ?: return null
    return Beacon(
        id = id,
        name = text("name") ?: "CAMX",
        model = text("model") ?: "CAMX",
        firmware = text("fw") ?: "",
        host = sourceHost,
        httpPort = port,
    )
}
