package dev.camx.remote

import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.parseDeviceState
import dev.camx.remote.protocol.shapeJog
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandTest {
    @Test
    fun encodesFlatObjectsWithExactFieldNames() {
        assertEquals("""{"op":"stop"}""", Command.Stop.encode(null, null))
        assertEquals("""{"op":"stop"}""", Command.Stop.encode(5, 6))
        assertEquals("""{"op":"arm","epoch":12346,"seq":1}""", Command.Arm.encode(12346, 1))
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
    }

    @Test
    fun refusesValuesTheFirmwareWouldReject() {
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(null, 1) }
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(1, 0) }
        assertFailsWith<IllegalArgumentException> { Command.Arm.encode(1, 4_294_967_296) }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(0, "say \"hi\"") }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(0, "back\\slash") }
        assertFailsWith<IllegalArgumentException> { Command.PresetSave(0, "seventeen chars!!") }
        assertFailsWith<IllegalArgumentException> { Command.PresetMove(8) }
        assertFailsWith<IllegalArgumentException> { Command.Motion(0.01) }
    }

    @Test
    fun jogShapingHasDeadZoneAndSnaps() {
        assertEquals(JogVector.Zero, shapeJog(0.1, 0.05))
        assertEquals(JogVector(1.0, 0.0), shapeJog(1.0, 0.0))
        assertEquals(JogVector(1.0, 0.0), shapeJog(3.0, 0.0)) // clamped to the pad rim
        assertEquals(JogVector(0.0, -1.0), shapeJog(0.0, -1.0))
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
        assertNull(parseDeviceState("""{"error":"unauthorized"}"""))
    }
}
