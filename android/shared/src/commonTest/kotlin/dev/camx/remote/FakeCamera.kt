package dev.camx.remote

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.MAX_COMMAND_BYTES
import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.JOG_MIN
import dev.camx.remote.protocol.MAX_SEQ
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.isValidPresetName
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs

/** In-memory camera simulating the firmware API v1 session, state, and motion preconditions. */
class FakeCamera(
    var epoch: Long = 1000,
    var seq: Long = 0,
    var armed: Boolean = false,
    var referenced: Boolean = true,
    var stopped: Boolean = false,
    var moving: Boolean = false,
) : CamxTransport {
    /** "GET" for state reads, the raw JSON body for commands. */
    val log = mutableListOf<String>()

    /** Replies to hand out instead of simulating, one per command. */
    val scripted = ArrayDeque<Reply>()
    var latencyMs = 0L
    var panDegrees = 0.0
    var tiltDegrees = 0.0
    var apiMinor = 1
    var fault = "ok"
    var settingsDirty = false
    var motion: MotionScales = MotionScales()
    val presets: MutableList<Preset> = MutableList(PRESET_SLOTS) { Preset() }

    private var jog: Pair<Double, Double> = ZERO_JOG

    val ops: List<String>
        get() = log.map { if (it == "GET") "GET" else body(it).requireString("op") }

    fun commands(op: String? = null): List<JsonObject> =
        log.filter { it != "GET" }
            .map(::body)
            .filter { op == null || it.requireString("op") == op }

    override suspend fun readState(): Reply {
        log += "GET"
        delay(latencyMs)
        return reply(200, "ok")
    }

    override suspend fun command(body: String): Reply {
        log += body
        delay(latencyMs)
        scripted.removeFirstOrNull()?.let { return it }

        val json = parseCommandObject(body) ?: return reply(400, "invalid")
        val op = json.strictString("op") ?: return reply(400, "invalid")
        val allowedKeys = ALLOWED_KEYS[op] ?: return reply(400, "invalid")
        if (!json.keys.all { it in allowedKeys }) return reply(400, "invalid")
        if (op == "stop") {
            return applyStop()
        }

        val commandEpoch = json.strictLong("epoch") ?: return reply(400, "invalid")
        val commandSeq = json.strictLong("seq") ?: return reply(400, "invalid")
        if (commandEpoch !in 0L..MAX_SEQ || commandSeq !in 1L..MAX_SEQ) {
            return reply(400, "invalid")
        }
        if (commandEpoch != epoch || commandSeq <= seq) {
            return reply(409, "stale")
        }
        seq = commandSeq

        return when (op) {
            "reference" -> applyReference(json)
            "arm" -> applyArm()
            "disarm" -> applyDisarm()
            "heartbeat" -> ok {}
            "jog" -> applyJog(json)
            "center" -> applyCenter(json)
            "preset_move" -> applyPresetMove(json)
            "preset_save" -> applyPresetSave(json)
            "preset_clear" -> applyPresetClear(json)
            "motion" -> applyMotion(json)
            else -> reply(400, "invalid")
        }
    }

    /** The 500 ms jog lease ran out: the camera brakes and forgets the jog vector. */
    fun expireJogLease() {
        jog = ZERO_JOG
        moving = true
    }

    fun state(result: String = "ok") = DeviceState(
        apiMinor = apiMinor,
        result = result,
        epoch = epoch,
        seq = seq,
        armed = armed,
        referenced = referenced,
        stopped = stopped,
        moving = moving,
        jogging = jog != ZERO_JOG,
        fault = fault,
        settingsDirty = settingsDirty,
        motion = motion,
        axes = listOf(
            Axis(panDegrees, minimum = PAN_MIN, maximum = PAN_MAX),
            Axis(tiltDegrees, minimum = TILT_MIN, maximum = TILT_MAX),
        ),
        presets = presets.toList(),
    )

    // Mirrors firmware controller.hpp stop(): the latch reports fault "stopped", and interrupted motion
    // invalidates the reference (the open-loop position is no longer trustworthy).
    private fun applyStop(): Reply = ok {
        if (moving || jog != ZERO_JOG) referenced = false
        stopped = true
        fault = "stopped"
        jog = ZERO_JOG
        moving = false
        rotate()
    }

    private fun applyReference(json: JsonObject): Reply {
        if (armed) return reply(409, "busy")
        val pan = json.strictDouble("pan") ?: return reply(400, "invalid")
        val tilt = json.strictDouble("tilt") ?: return reply(400, "invalid")
        if (pan !in PAN_MIN..PAN_MAX || tilt !in TILT_MIN..TILT_MAX) {
            return reply(400, "range")
        }
        return ok {
            panDegrees = pan
            tiltDegrees = tilt
            referenced = true
            stopped = false
            fault = "ok"
            rotate()
        }
    }

    private fun applyArm(): Reply = when {
        stopped -> reply(409, "stopped")
        armed -> reply(409, "busy")
        !referenced -> reply(409, "not_referenced")
        else -> ok { armed = true }
    }

    private fun applyDisarm(): Reply = ok {
        armed = false
        referenced = false
        jog = ZERO_JOG
        moving = false
        settingsDirty = false
        rotate()
    }

    private fun applyJog(json: JsonObject): Reply {
        if (stopped) return reply(409, "stopped")
        if (!armed) return reply(409, "not_armed")
        val pan = json.strictDouble("pan") ?: return reply(400, "invalid")
        val tilt = json.strictDouble("tilt") ?: return reply(400, "invalid")
        if (!isValidJogComponent(pan) || !isValidJogComponent(tilt)) {
            return reply(400, "range")
        }
        val requested = pan to tilt
        return when {
            requested == ZERO_JOG -> ok {
                val wasActive = moving || jog != ZERO_JOG
                jog = ZERO_JOG
                moving = wasActive
            }
            jog != ZERO_JOG && requested == jog -> ok {}
            moving || jog != ZERO_JOG -> reply(409, "busy")
            else -> ok {
                jog = requested
                moving = true
            }
        }
    }

    private fun applyCenter(json: JsonObject): Reply {
        validateOptionalMoveOptions(json)?.let { return it }
        return when {
            stopped -> reply(409, "stopped")
            !armed -> reply(409, "not_armed")
            moving || jog != ZERO_JOG -> reply(409, "busy")
            else -> ok {
                panDegrees = 0.0
                tiltDegrees = 0.0
            }
        }
    }

    private fun applyPresetMove(json: JsonObject): Reply {
        val slot = json.validSlot() ?: return reply(400, "invalid")
        validateOptionalMoveOptions(json)?.let { return it }
        val preset = presets[slot]
        if (!preset.valid) return reply(400, "invalid")
        return when {
            stopped -> reply(409, "stopped")
            !armed -> reply(409, "not_armed")
            moving || jog != ZERO_JOG -> reply(409, "busy")
            else -> ok {
                panDegrees = preset.pan
                tiltDegrees = preset.tilt
            }
        }
    }

    private fun applyPresetSave(json: JsonObject): Reply {
        val slot = json.validSlot() ?: return reply(400, "invalid")
        val name = if ("name" in json) {
            json.strictString("name") ?: return reply(400, "invalid")
        } else {
            presets[slot].name
        }
        if (!isValidPresetName(name)) return reply(400, "invalid")
        return when {
            !referenced -> reply(409, "not_referenced")
            moving || jog != ZERO_JOG -> reply(409, "busy")
            else -> ok {
                presets[slot] = Preset(valid = true, pan = panDegrees, tilt = tiltDegrees, name = name)
                if (armed) settingsDirty = true
            }
        }
    }

    private fun applyPresetClear(json: JsonObject): Reply {
        val slot = json.validSlot() ?: return reply(400, "invalid")
        return ok {
            presets[slot] = Preset()
            if (armed) settingsDirty = true
        }
    }

    private fun applyMotion(json: JsonObject): Reply {
        if ("speed" !in json && "accel" !in json && "jerk" !in json) {
            return reply(400, "invalid")
        }
        val nextSpeed = readOptionalScale(json, "speed", motion.speed) ?: return reply(400, "invalid")
        val nextAccel = readOptionalScale(json, "accel", motion.accel) ?: return reply(400, "invalid")
        val nextJerk = readOptionalScale(json, "jerk", motion.jerk) ?: return reply(400, "invalid")
        if (nextSpeed !in SPEED_SCALE_MIN..SPEED_SCALE_MAX ||
            nextAccel !in SPEED_SCALE_MIN..SPEED_SCALE_MAX ||
            nextJerk !in SPEED_SCALE_MIN..SPEED_SCALE_MAX
        ) {
            return reply(400, "range")
        }
        return ok {
            motion = MotionScales(speed = nextSpeed, accel = nextAccel, jerk = nextJerk)
        }
    }

    private fun validateOptionalMoveOptions(json: JsonObject): Reply? {
        if ("speed" in json) {
            val speed = json.strictDouble("speed") ?: return reply(400, "invalid")
            if (speed !in SPEED_SCALE_MIN..SPEED_SCALE_MAX) return reply(400, "range")
        }
        if ("retarget" in json && json.strictBoolean("retarget") == null) {
            return reply(400, "invalid")
        }
        return null
    }

    private fun readOptionalScale(json: JsonObject, key: String, fallback: Double): Double? =
        if (key in json) json.strictDouble(key) else fallback

    private fun parseCommandObject(body: String): JsonObject? {
        if (body.isEmpty() || body.encodeToByteArray().size > MAX_COMMAND_BYTES) return null
        // Firmware's flat JSON parser rejects backslash escapes anywhere in command bodies.
        if ('\\' in body) return null
        val parsed = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        if (parsed.size > MAX_COMMAND_FIELDS) return null
        if (parsed.values.any { it !is JsonPrimitive || it is JsonNull }) return null
        return parsed
    }

    private fun JsonObject.validSlot(): Int? {
        val slot = strictLong("slot") ?: return null
        return if (slot in 0L until PRESET_SLOTS) slot.toInt() else null
    }

    private fun isValidJogComponent(component: Double): Boolean =
        component.isFinite() && (component == 0.0 || abs(component) in JOG_MIN..1.0)

    private fun rotate() {
        epoch++
        seq = 0
    }

    private inline fun ok(change: () -> Unit): Reply {
        change()
        return reply(200, "ok")
    }

    private fun reply(status: Int, result: String) = Reply.State(status, state(result))

    private fun body(text: String) = Json.parseToJsonElement(text).jsonObject

    private companion object {
        const val MAX_COMMAND_FIELDS = 24
        const val PAN_MIN = -170.0
        const val PAN_MAX = 170.0
        const val TILT_MIN = -30.0
        const val TILT_MAX = 50.0
        val ZERO_JOG = 0.0 to 0.0
        val ALLOWED_KEYS: Map<String, Set<String>> = mapOf(
            "stop" to setOf("op", "epoch", "seq"),
            "reference" to setOf("op", "epoch", "seq", "pan", "tilt"),
            "arm" to setOf("op", "epoch", "seq"),
            "disarm" to setOf("op", "epoch", "seq"),
            "heartbeat" to setOf("op", "epoch", "seq"),
            "jog" to setOf("op", "epoch", "seq", "pan", "tilt"),
            "center" to setOf("op", "epoch", "seq", "speed", "retarget"),
            "preset_move" to setOf("op", "epoch", "seq", "slot", "speed", "retarget"),
            "preset_save" to setOf("op", "epoch", "seq", "slot", "name"),
            "preset_clear" to setOf("op", "epoch", "seq", "slot"),
            "motion" to setOf("op", "epoch", "seq", "speed", "accel", "jerk"),
        )
    }
}

internal fun JsonObject.requireString(key: String): String =
    requireNotNull(this[key]?.jsonPrimitive?.content) { "Missing string field '$key' in $this" }

internal fun JsonObject.requireLong(key: String): Long =
    requireNotNull(this[key]?.jsonPrimitive?.longOrNull) { "Missing long field '$key' in $this" }

internal fun JsonObject.requireDouble(key: String): Double =
    requireNotNull(this[key]?.jsonPrimitive?.doubleOrNull) { "Missing double field '$key' in $this" }

private fun JsonObject.strictString(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private fun JsonObject.strictLong(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (!primitive.isString) primitive.longOrNull else null
}

private fun JsonObject.strictDouble(key: String): Double? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (!primitive.isString) primitive.doubleOrNull?.takeIf(Double::isFinite) else null
}

private fun JsonObject.strictBoolean(key: String): Boolean? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (!primitive.isString) primitive.booleanOrNull else null
}
