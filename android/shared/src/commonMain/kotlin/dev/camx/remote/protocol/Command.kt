package dev.camx.remote.protocol

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val PRESET_SLOTS = 8
const val PRESET_NAME_MAX = 16
const val MAX_SEQ = 4_294_967_295L
const val SPEED_SCALE_MIN = 0.05
const val SPEED_SCALE_MAX = 1.0
const val SPEED_SCALE_STEP = 0.05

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
    data class Reference(val pan: Double, val tilt: Double) : Command("reference") {
        init {
            require(pan.isFinite() && tilt.isFinite()) { "reference angles must be finite" }
        }
    }
    data class Jog(val vector: JogVector) : Command("jog") {
        override val needsOwnership = true
    }
    data object Center : Command("center") {
        override val needsOwnership = true
    }
    data class Motion(val speed: Double) : Command("motion") {
        init {
            require(isValidSpeedScale(speed)) {
                "speed scale must be $SPEED_SCALE_MIN..$SPEED_SCALE_MAX"
            }
        }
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

    private fun JsonObjectBuilder.writeFields() {
        when (this@Command) {
            is Reference -> {
                put("pan", pan)
                put("tilt", tilt)
            }
            is Jog -> {
                put("pan", vector.pan)
                put("tilt", vector.tilt)
            }
            is Motion -> put("speed", speed)
            is PresetMove -> put("slot", slot)
            is PresetSave -> {
                put("slot", slot)
                put("name", name)
            }
            is PresetClear -> put("slot", slot)
            Stop, Heartbeat, Arm, Disarm, Center -> Unit
        }
    }

    /** STOP carries no session fields; every other command needs [epoch] and [seq]. */
    fun encode(epoch: Long?, seq: Long?): String {
        if (this is Stop) {
            return buildJsonObject { put("op", op) }.toString()
        }
        val sessionEpoch = requireNotNull(epoch) { "$op needs epoch" }
        val sessionSeq = requireNotNull(seq) { "$op needs seq" }
        require(sessionEpoch in 0L..MAX_SEQ) { "epoch out of range" }
        require(sessionSeq in 1L..MAX_SEQ) { "seq out of range" }
        return buildJsonObject {
            put("op", op)
            put("epoch", sessionEpoch)
            put("seq", sessionSeq)
            writeFields()
        }.toString()
    }
}

private fun requireSlot(slot: Int) = require(isValidPresetSlot(slot)) { "slot must be 0..7" }

/** Valid preset slot index in `0 until PRESET_SLOTS` (0..7). */
fun isValidPresetSlot(slot: Int): Boolean = slot in 0 until PRESET_SLOTS

/** Valid runtime speed scale in [SPEED_SCALE_MIN]..[SPEED_SCALE_MAX] (0.05..1.0). */
fun isValidSpeedScale(speed: Double): Boolean =
    speed.isFinite() && speed in SPEED_SCALE_MIN..SPEED_SCALE_MAX

/** Up to 16 printable ASCII characters other than `"` and `\`, so it never needs escaping. */
fun isValidPresetName(name: String): Boolean =
    name.length <= PRESET_NAME_MAX && name.all { it in ' '..'~' && it != '"' && it != '\\' }
