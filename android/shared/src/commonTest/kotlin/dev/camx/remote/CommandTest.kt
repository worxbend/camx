package dev.camx.remote

import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.JOG_DEFAULT_DEAD_ZONE
import dev.camx.remote.protocol.JOG_MIN
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.MAX_SEQ
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.PRESET_NAME_MAX
import dev.camx.remote.protocol.Pose
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.SPEED_SCALE_STEP
import dev.camx.remote.protocol.isValidPresetName
import dev.camx.remote.protocol.parseDeviceState
import dev.camx.remote.protocol.shapeJog
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandTest {
    @Test
    fun encodesFlatObjectsWithExactFieldNames() {
        assertEquals("""{"op":"stop"}""", Command.Stop.encode(null, null))
        assertEquals("""{"op":"stop"}""", Command.Stop.encode(5, 6))
        assertEquals("""{"op":"arm","epoch":12346,"seq":1}""", Command.Arm.encode(12346, 1))
        assertEquals("""{"op":"disarm","epoch":12346,"seq":2}""", Command.Disarm.encode(12346, 2))
        assertEquals("""{"op":"heartbeat","epoch":7,"seq":3}""", Command.Heartbeat.encode(7, 3))
        assertEquals(
            """{"op":"jog","epoch":12346,"seq":4,"pan":0.5,"tilt":-1.0}""",
            Command.Jog(JogVector(0.5, -1.0)).encode(12346, 4),
        )
        assertEquals(
            """{"op":"reference","epoch":1,"seq":2,"pan":0.0,"tilt":12.5}""",
            Command.Reference(0.0, 12.5).encode(1, 2),
        )
        assertEquals("""{"op":"center","epoch":1,"seq":2}""", Command.Center.encode(1, 2))
        assertEquals("""{"op":"motion","epoch":1,"seq":2,"speed":0.25}""", Command.Motion(0.25).encode(1, 2))
        assertEquals("""{"op":"preset_move","epoch":1,"seq":2,"slot":3}""", Command.PresetMove(3).encode(1, 2))
        assertEquals("""{"op":"preset_clear","epoch":1,"seq":2,"slot":7}""", Command.PresetClear(7).encode(1, 2))
        assertEquals(
            """{"op":"preset_save","epoch":1,"seq":2,"slot":0,"name":"Desk wide"}""",
            Command.PresetSave(0, "Desk wide").encode(1, 2),
        )
        assertEquals(
            """{"op":"preset_save","epoch":1,"seq":2,"slot":0,"name":""}""",
            Command.PresetSave(0, "").encode(1, 2),
        )
    }

    @Test
    fun needsOwnershipAcrossAllElevenCommandVariants() {
        val expectations = listOf(
            Command.Stop to false,
            Command.Heartbeat to false,
            Command.Arm to false,
            Command.Disarm to false,
            Command.Reference(0.0, 0.0) to false,
            Command.Jog(JogVector(0.5, 0.0)) to true,
            Command.Center to true,
            Command.Motion(0.5) to false,
            Command.PresetMove(0) to true,
            Command.PresetSave(0, "Desk") to false,
            Command.PresetClear(0) to false,
        )
        assertEquals(11, expectations.size)
        for ((command, expected) in expectations) {
            assertEquals(expected, command.needsOwnership, "needsOwnership mismatch for ${command.op}")
        }
    }

    @Test
    fun refusesValuesTheFirmwareWouldReject() {
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(null, 1) }
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(1, null) }
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(1, 0) }
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(1, 4_294_967_296) }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(0, "say \"hi\"") }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(0, "back\\slash") }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(0, "seventeen chars!!") }
        assertFailsWith<IllegalArgumentException> { Command.PresetMove(-1) }
        assertFailsWith<IllegalArgumentException> { Command.PresetMove(8) }
        assertFailsWith<IllegalArgumentException> { Command.PresetClear(-1) }
        assertFailsWith<IllegalArgumentException> { Command.PresetClear(8) }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(-1, "ok") }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(8, "ok") }
        assertFailsWith<IllegalArgumentException> { Command.Motion(0.01) }
        assertFailsWith<IllegalArgumentException> { Command.Motion(0.049) }
        assertFailsWith<IllegalArgumentException> { Command.Motion(1.001) }
        assertEquals(0.05, Command.Motion(SPEED_SCALE_MIN).speed)
        assertEquals(1.0, Command.Motion(SPEED_SCALE_MAX).speed)
    }

    @Test
    fun validatesPresetNameBoundaries() {
        assertTrue(isValidPresetName(""))
        assertTrue(isValidPresetName(" "))
        assertTrue(isValidPresetName("A".repeat(PRESET_NAME_MAX)))
        assertTrue(isValidPresetName("Desk 1-2_3!~"))

        assertFalse(isValidPresetName("A".repeat(PRESET_NAME_MAX + 1)))
        assertFalse(isValidPresetName("bad\"quote"))
        assertFalse(isValidPresetName("bad\\slash"))
        assertFalse(isValidPresetName("line\nbreak"))
        assertFalse(isValidPresetName("tab\tchar"))
        assertFalse(isValidPresetName("ctrl\u001fchar"))
        assertFalse(isValidPresetName("del\u007fchar"))
        assertFalse(isValidPresetName("caf\u00e9"))
    }

    @Test
    fun jogShapingHasDeadZoneAndSnaps() {
        assertEquals(JogVector.Zero, shapeJog(0.1, 0.05))
        assertEquals(JogVector(1.0, 0.0), shapeJog(1.0, 0.0))
        assertEquals(JogVector(1.0, 0.0), shapeJog(3.0, 0.0)) // clamped to the pad rim
        assertEquals(JogVector(0.0, -1.0), shapeJog(0.0, -1.0))
        val clampedDiagonal = shapeJog(2.0, 2.0)
        assertEquals(clampedDiagonal.pan, clampedDiagonal.tilt)
        assertTrue(clampedDiagonal.pan in 0.65..0.75, "diagonal clamped to unit disk: $clampedDiagonal")
        val small = shapeJog(0.17, 0.0)
        assertEquals(0.0, small.tilt)
        repeat(200) { i ->
            val v = shapeJog(kotlin.math.cos(i * 0.1) * (i / 200.0), kotlin.math.sin(i * 0.1) * (i / 200.0))
            for (c in listOf(v.pan, v.tilt)) assertTrue(c == 0.0 || abs(c) in 0.025..1.0, "component $c")
        }
    }

    @Test
    fun jogShapingLocksToAnAxisWhenTheDragIsNearlyStraight() {
        assertEquals(0.0, shapeJog(0.9, 0.2).tilt, "a little vertical drift on a pan drag is ignored")
        assertEquals(0.0, shapeJog(-0.15, 0.8).pan, "a little horizontal drift on a tilt drag is ignored")
        val diagonal = shapeJog(0.6, 0.6)
        assertTrue(diagonal.pan > 0 && diagonal.tilt > 0, "a deliberate diagonal keeps both axes")
    }

    @Test
    fun parsesTheFirmwareStateBody() {
        val body = """{"firmware":"camx-mini-1.1.0","api":1,"api_minor":1,"result":"ok","epoch":4021,"seq":7,
            "armed":true,"referenced":true,"stopped":false,"moving":false,"jogging":false,"queued":false,
            "fault":"ok","commissioned":false,"storage_ok":true,"settings_dirty":false,"eta":0.000,
            "motion":{"speed":1.000000,"accel":1.000000,"jerk":1.000000},"axes":[
            {"degrees":12.5,"target":12.5,"steps":100,"velocity":0.0,"accel_now":0.0,"motor_steps":4096.0,
             "reduction":5.0,"minimum":-170.0,"maximum":170.0,"speed":30.0,"acceleration":10.0,"jerk":80.0,"inverted":false},
            {"degrees":-3.25,"target":-3.25,"steps":-20,"velocity":0.0,"accel_now":0.0,"motor_steps":4096.0,
             "reduction":5.0,"minimum":-30.0,"maximum":50.0,"speed":30.0,"acceleration":10.0,"jerk":80.0,"inverted":false}],
            "max_tick_gap_us":300,"max_tick_cost_us":20,"timing_faults":0,
            "last_pose":{"valid":true,"pan":1.5,"tilt":-2.0},
            "presets":[{"valid":true,"pan":10.0,"tilt":5.0,"name":"Desk"},{"valid":false,"pan":0,"tilt":0,"name":""}]}"""
        val state = assertNotNull(parseDeviceState(body))
        assertEquals(4021, state.epoch)
        assertEquals(7, state.seq)
        assertEquals(12.5, state.pan.degrees)
        assertEquals(50.0, state.tilt.maximum)
        assertEquals(1.5, state.lastPose.pan)
        assertEquals("Desk", state.presets[0].name)
        assertEquals(FirmwareCode.Ok, state.resultCode)
        assertEquals(FirmwareCode.Ok, state.faultCode)
        assertFalse(state.hasFault)
        assertFalse(state.isTimingFault)
        assertTrue(state.supportsV11)
        assertNull(parseDeviceState("""{"error":"unauthorized"}"""))
    }

    @Test
    fun parsesFirmware100StateWithOmittedOptionalFieldsAndIgnoresUnknownKeys() {
        val v100Body = """{"firmware":"camx-mini-1.0.0","api":1,"result":"ok","epoch":55,"seq":2,
            "armed":false,"referenced":true,"stopped":false,"moving":false,
            "future_root_field":{"nested":true},"axes":[
            {"degrees":5.0,"minimum":-170.0,"maximum":170.0,"future_axis_metric":123},
            {"degrees":-2.0,"minimum":-30.0,"maximum":50.0}]}"""
        val state = assertNotNull(parseDeviceState(v100Body))
        assertEquals(0, state.apiMinor)
        assertFalse(state.supportsV11)
        assertFalse(state.jogging)
        assertFalse(state.queued)
        assertEquals(0.0, state.eta)
        assertEquals(MotionScales(1.0, 1.0, 1.0), state.motion)
        assertEquals(Pose(false, 0.0, 0.0), state.lastPose)
        assertTrue(state.presets.isEmpty())
        assertEquals(5.0, state.pan.target)
        assertEquals(-2.0, state.tilt.target)
    }

    @Test
    fun mapsFirmwareCodesRoundTripAndUnknown() {
        val known = listOf(
            "ok" to FirmwareCode.Ok,
            "busy" to FirmwareCode.Busy,
            "not_armed" to FirmwareCode.NotArmed,
            "not_referenced" to FirmwareCode.NotReferenced,
            "stopped" to FirmwareCode.Stopped,
            "stale" to FirmwareCode.Stale,
            "range" to FirmwareCode.Range,
            "invalid" to FirmwareCode.Invalid,
            "storage" to FirmwareCode.Storage,
            "timing_fault" to FirmwareCode.TimingFault,
        )
        for ((wire, expected) in known) {
            val parsed = FirmwareCode.fromWire(wire)
            assertEquals(expected, parsed)
            assertEquals(wire, parsed.wireValue)
        }
        val unknown = FirmwareCode.fromWire("future_code")
        assertEquals(FirmwareCode.Unknown("future_code"), unknown)
        assertEquals("future_code", unknown.wireValue)
    }

    @Test
    fun validatesDeviceStateAndModelInvariants() {
        val validAxes = listOf(
            Axis(0.0, minimum = -170.0, maximum = 170.0, speed = 30.0),
            Axis(0.0, minimum = -30.0, maximum = 50.0, speed = 30.0),
        )
        val timingFaultState = DeviceState(
            apiMinor = 0,
            result = "stopped",
            fault = "timing_fault",
            epoch = 0L,
            seq = MAX_SEQ,
            armed = false,
            referenced = false,
            stopped = true,
            moving = false,
            axes = validAxes,
        )
        assertEquals(FirmwareCode.Stopped, timingFaultState.resultCode)
        assertEquals(FirmwareCode.TimingFault, timingFaultState.faultCode)
        assertTrue(timingFaultState.hasFault)
        assertTrue(timingFaultState.isTimingFault)
        assertFalse(timingFaultState.supportsV11)

        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(apiMinor = -1) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(axes = emptyList()) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(axes = validAxes.take(1)) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(axes = validAxes + validAxes[0]) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(epoch = -1L) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(epoch = MAX_SEQ + 1) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(seq = -1L) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(seq = MAX_SEQ + 1) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(eta = -0.1) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(eta = Double.NaN) }
        assertFailsWith<IllegalArgumentException> {
            timingFaultState.copy(presets = List(9) { Preset() })
        }

        assertFailsWith<IllegalArgumentException> { Axis(Double.NaN, minimum = -10.0, maximum = 10.0) }
        assertFailsWith<IllegalArgumentException> { Axis(0.0, target = Double.POSITIVE_INFINITY, minimum = -10.0, maximum = 10.0) }
        assertFailsWith<IllegalArgumentException> { Axis(0.0, minimum = 10.0, maximum = 10.0) }
        assertFailsWith<IllegalArgumentException> { Axis(0.0, minimum = 10.0, maximum = -10.0) }
        assertFailsWith<IllegalArgumentException> { Axis(0.0, minimum = -Double.MAX_VALUE, maximum = Double.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { Axis(0.0, minimum = -1e308, maximum = 1e308) }
        assertEquals(2e307, Axis(0.0, minimum = -1e307, maximum = 1e307).let { it.maximum - it.minimum })
        assertFailsWith<IllegalArgumentException> { Axis(0.0, minimum = -10.0, maximum = 10.0, speed = -1.0) }
        assertFailsWith<IllegalArgumentException> { MotionScales(speed = 0.0) }
        assertFailsWith<IllegalArgumentException> { MotionScales(accel = -0.5) }
        assertFailsWith<IllegalArgumentException> { MotionScales(jerk = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { Pose(valid = true, pan = Double.NaN, tilt = 0.0) }
        assertFailsWith<IllegalArgumentException> { Preset(valid = true, pan = 0.0, tilt = Double.NEGATIVE_INFINITY) }

        assertEquals(64, timingFaultState.copy(firmware = "f".repeat(64)).firmware.length)
        assertEquals("", timingFaultState.copy(firmware = "").firmware)
        assertEquals(64, timingFaultState.copy(result = "r".repeat(64)).result.length)
        assertEquals(64, timingFaultState.copy(fault = "e".repeat(64)).fault.length)
        assertEquals(64, Preset(name = "p".repeat(64)).name.length)
        assertEquals("", Preset(name = "").name)

        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(firmware = "f".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(firmware = "fw\n1.0") }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(firmware = "fw\u202e1.0") }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(result = "") }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(result = "r".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(result = "ok\u0000") }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(result = "ok\u007f") }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(fault = "") }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(fault = "e".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(fault = "bad\tfault") }
        assertFailsWith<IllegalArgumentException> { timingFaultState.copy(fault = "bad\u202efault") }
        assertFailsWith<IllegalArgumentException> { Preset(name = "p".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { Preset(name = "desk\n1") }
        assertFailsWith<IllegalArgumentException> { Preset(name = "desk\u202e1") }
        assertFailsWith<IllegalArgumentException> { Preset(name = "caf\u00e9") }
    }

    @Test
    fun parseDeviceStateRejectsInvalidVersionAndPayloadInvariants() {
        val validJson = """{"api":1,"epoch":1,"seq":0,"armed":false,"referenced":false,"stopped":false,"moving":false,
            "axes":[{"degrees":0,"minimum":-170,"maximum":170},{"degrees":0,"minimum":-30,"maximum":50}]}"""
        assertNotNull(parseDeviceState(validJson))
        assertNull(parseDeviceState(validJson.replace("\"api\":1", "\"api\":0")))
        assertNull(parseDeviceState(validJson.replace("\"api\":1", "\"api\":2")))
        assertNull(parseDeviceState(validJson.replace("\"api\":1", "\"api\":1,\"api_minor\":-1")))
        assertNull(parseDeviceState(validJson.replace("\"epoch\":1", "\"epoch\":-1")))
        assertNull(parseDeviceState(validJson.replace("\"minimum\":-170,\"maximum\":170", "\"minimum\":170,\"maximum\":170")))
        assertNull(parseDeviceState(validJson.replace("\"minimum\":-170,\"maximum\":170", "\"minimum\":170,\"maximum\":-170")))
        assertNull(parseDeviceState(validJson.replace("\"minimum\":-170,\"maximum\":170", "\"minimum\":-1e308,\"maximum\":1e308")))
        assertNull(parseDeviceState(validJson.replace(",{\"degrees\":0,\"minimum\":-30,\"maximum\":50}", "")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"eta\":-1.0")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"motion\":{\"speed\":0}")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"firmware\":\"${"f".repeat(65)}\"")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"firmware\":\"fw\\u202e1\"")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"result\":\"\"")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"result\":\"ok\\n\"")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"fault\":\"\"")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"fault\":\"bad\\u0007\"")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"presets\":[{\"valid\":true,\"pan\":0,\"tilt\":0,\"name\":\"${"p".repeat(65)}\"}]")))
        assertNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"presets\":[{\"valid\":true,\"pan\":0,\"tilt\":0,\"name\":\"bad\\u202ename\"}]")))
        assertNotNull(parseDeviceState(validJson.replace("\"moving\":false", "\"moving\":false,\"result\":\"future_status_code\",\"presets\":[{\"valid\":true,\"pan\":0,\"tilt\":0,\"name\":\"${"p".repeat(64)}\"}]")))
        assertNull(parseDeviceState("{not json"))
    }

    @Test
    fun validatesCommandInvariantsAndConstants() {
        assertEquals(0.05, SPEED_SCALE_MIN)
        assertEquals(1.0, SPEED_SCALE_MAX)
        assertEquals(0.05, SPEED_SCALE_STEP)
        assertEquals(0.025, JOG_MIN)
        assertEquals(0.15, JOG_DEFAULT_DEAD_ZONE)

        assertEquals("""{"op":"arm","epoch":0,"seq":1}""", Command.Arm.encode(0L, 1L))
        assertEquals("""{"op":"arm","epoch":4294967295,"seq":4294967295}""", Command.Arm.encode(MAX_SEQ, MAX_SEQ))
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(-1L, 1L) }
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(MAX_SEQ + 1, 1L) }
        assertFailsWith<IllegalArgumentException> { Command.Reference(Double.NaN, 0.0) }
        assertFailsWith<IllegalArgumentException> { Command.Reference(0.0, Double.NaN) }
        assertFailsWith<IllegalArgumentException> { Command.Reference(0.0, Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { Command.Motion(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { Command.Motion(1.05) }
    }

    @Test
    fun validatesJogVectorAndShapeJogEdgeCases() {
        assertEquals(JogVector(JOG_MIN, -1.0), JogVector(0.025, -1.0))
        assertTrue(JogVector.Zero.isZero)
        assertFalse(JogVector(JOG_MIN, 0.0).isZero)
        assertEquals(0.75, JogVector(0.5, -0.25).distanceTo(JogVector(-0.25, -0.5)), 1e-9)

        assertFailsWith<IllegalArgumentException> { JogVector(Double.NaN, 0.0) }
        assertFailsWith<IllegalArgumentException> { JogVector(0.0, Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { JogVector(0.01, 0.0) }
        assertFailsWith<IllegalArgumentException> { JogVector(0.0, -0.02) }
        assertFailsWith<IllegalArgumentException> { JogVector(1.01, 0.0) }

        assertEquals(JogVector.Zero, shapeJog(Double.NaN, 0.5))
        assertEquals(JogVector.Zero, shapeJog(0.5, Double.POSITIVE_INFINITY))
        assertFailsWith<IllegalArgumentException> { shapeJog(0.5, 0.0, deadZone = -0.1) }
        assertFailsWith<IllegalArgumentException> { shapeJog(0.5, 0.0, deadZone = 1.0) }
        assertFailsWith<IllegalArgumentException> { shapeJog(0.5, 0.0, deadZone = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { shapeJog(0.5, 0.0, axisLock = -0.1) }
        assertFailsWith<IllegalArgumentException> { shapeJog(0.5, 0.0, axisLock = Double.POSITIVE_INFINITY) }

        val tinyNegative = shapeJog(-0.16, 0.0)
        assertEquals(0.0.toBits(), tinyNegative.pan.toBits())
        assertEquals(0.0.toBits(), tinyNegative.tilt.toBits())
    }
}
