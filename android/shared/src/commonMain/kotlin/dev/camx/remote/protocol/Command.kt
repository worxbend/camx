package dev.camx.remote.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val PRESET_SLOTS = 8
const val PRESET_NAME_MAX = 16
const val MAX_SEQ = 4_294_967_295L

/**
 * Commands the remote sends. Encoding is one flat JSON object with plain numbers,
 * the only dialect firmware json.hpp accepts.
 */
sealed class Command(val op: String) {
    /** Movement needs this app to own the armed session. */
    open val needsOwnership: Boolean = false

    data object Stop : Command("stop")
    data object Heartbeat : Command("heartbeat")
    data object Arm : Command("arm")
    data object Disarm : Command("disarm")
    data class Reference(val pan: Double, val tilt: Double) : Command("reference")
    data class Jog(val vector: JogVector) : Command("jog") {
        override val needsOwnership = true
    }
    data object Center : Command("center") {
        override val needsOwnership = true
    }
    data class Motion(val speed: Double) : Command("motion") {
        init { require(speed in 0.05..1.0) { "speed scale must be 0.05..1" } }
    }
    data class PresetMove(val slot: Int) : Command("preset_move") {
        init { requireSlot(slot) }
        override val needsOwnership = true
    }
    data class PresetSave(val slot: Int, val name: String) : Command("preset_save") {
        init {
            requireSlot(slot)
            require(isValidPresetName(name)) { "invalid preset name" }
        }
    }
    data class PresetClear(val slot: Int) : Command("preset_clear") {
        init { requireSlot(slot) }
    }

    private fun fields(): List<Pair<String, JsonPrimitive>> = when (this) {
        is Reference -> listOf("pan" to JsonPrimitive(pan), "tilt" to JsonPrimitive(tilt))
        is Jog -> listOf("pan" to JsonPrimitive(vector.pan), "tilt" to JsonPrimitive(vector.tilt))
        is Motion -> listOf("speed" to JsonPrimitive(speed))
        is PresetMove -> listOf("slot" to JsonPrimitive(slot))
        is PresetSave -> listOf("slot" to JsonPrimitive(slot), "name" to JsonPrimitive(name))
        is PresetClear -> listOf("slot" to JsonPrimitive(slot))
        Stop, Heartbeat, Arm, Disarm, Center -> emptyList()
    }

    /** STOP carries no session fields; every other command needs [epoch] and [seq]. */
    fun encode(epoch: Long?, seq: Long?): String {
        val session = if (this is Stop) {
            emptyList()
        } else {
            requireNotNull(epoch) { "$op needs epoch" }
            requireNotNull(seq) { "$op needs seq" }
            require(seq in 1..MAX_SEQ) { "seq out of range" }
            listOf("epoch" to JsonPrimitive(epoch), "seq" to JsonPrimitive(seq))
        }
        return JsonObject(linkedMapOf("op" to JsonPrimitive(op), *session.toTypedArray(), *fields().toTypedArray()))
            .toString()
    }
}

private fun requireSlot(slot: Int) = require(slot in 0 until PRESET_SLOTS) { "slot must be 0..7" }

/** Up to 16 printable ASCII characters other than `"` and `\`, so it never needs escaping. */
fun isValidPresetName(name: String): Boolean =
    name.length <= PRESET_NAME_MAX && name.all { it in ' '..'~' && it != '"' && it != '\\' }
