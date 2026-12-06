package dev.camx.remote

import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.session.CamxSession
import dev.camx.remote.session.Link
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionTest {
    private fun TestScope.session(camera: FakeCamera): CamxSession =
        CamxSession(camera, backgroundScope, now = { testScheduler.currentTime }).also {
            it.start()
            runCurrent()
        }

    /** Starts a session and arms it from this app; the log is cleared afterwards. */
    private suspend fun TestScope.armed(camera: FakeCamera): CamxSession {
        val session = session(camera)
        assertTrue(session.send(Command.Arm))
        assertTrue(session.state.value.owned)
        camera.log.clear()
        return session
    }

    @Test
    fun readsStateBeforeTheFirstCommand() = runTest {
        val camera = FakeCamera(epoch = 77, seq = 9)
        val session = session(camera)
        session.send(Command.Arm)
        assertEquals(listOf("GET", "arm"), camera.ops)
        val arm = camera.commands("arm").single()
        assertEquals(77, arm["epoch"]!!.jsonPrimitive.long)
        assertEquals(10, arm["seq"]!!.jsonPrimitive.long)
    }

    @Test
    fun seqIncreasesAndEpochIsAdoptedFromEveryReply() = runTest {
        val camera = FakeCamera(epoch = 500, seq = 3)
        val session = session(camera)
        session.send(Command.Arm) // seq 4
        session.send(Command.Disarm) // seq 5, device rotates to epoch 501 / seq 0
        session.send(Command.Reference(0.0, 0.0)) // must use epoch 501, seq 1
        val sent = camera.commands().map { it["epoch"]!!.jsonPrimitive.long to it["seq"]!!.jsonPrimitive.long }
        assertEquals(listOf(500L to 4L, 500L to 5L, 501L to 1L), sent)
        assertFalse(session.state.value.owned)
    }

    @Test
    fun heartbeatsEverySecondWhileOwnedAndArmed() = runTest {
        val camera = FakeCamera()
        armed(camera)
        advanceTimeBy(5_100)
        val beats = camera.ops.count { it == "heartbeat" }
        assertTrue(beats in 4..5, "heartbeats: $beats")
    }

    @Test
    fun neverAutoArmsOrHeartbeatsASessionItDidNotArm() = runTest {
        val camera = FakeCamera(armed = true, seq = 40) // armed by an earlier run or another controller
        val session = session(camera)
        advanceTimeBy(5_000)
        assertFalse(session.state.value.owned)
        assertTrue(camera.ops.all { it == "GET" }, "ops: ${camera.ops}")
    }

    @Test
    fun foreignSequenceDropsOwnership() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        camera.seq += 5 // someone else sent commands
        advanceTimeBy(800)
        assertFalse(session.state.value.owned)
        val after = camera.log.size
        advanceTimeBy(3_000)
        assertTrue(camera.ops.drop(after).all { it == "GET" })
    }

    @Test
    fun renewsAnUnchangedJogWithinTheLeaseAndSendsZeroOnRelease() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(2_000)
        val jogs = camera.commands("jog")
        assertTrue(jogs.size >= 7, "jogs: ${jogs.size}")
        assertTrue(jogs.all { it["pan"]!!.jsonPrimitive.content == "0.5" })
        assertEquals(0, camera.ops.count { it == "heartbeat" }, "jog renewals already feed the watchdog")
        session.setJog(JogVector.Zero) // finger lifted or drag cancelled
        advanceTimeBy(60)
        val last = camera.commands("jog").last()
        assertEquals("0.0", last["pan"]!!.jsonPrimitive.content)
        assertEquals("0.0", last["tilt"]!!.jsonPrimitive.content)
        assertFalse(session.state.value.jogActive)
    }

    @Test
    fun jogRenewalGapsStayUnderTheLease() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        val times = mutableListOf<Long>()
        session.setJog(JogVector(0.0, -0.3))
        repeat(60) {
            val before = camera.commands("jog").size
            advanceTimeBy(50)
            if (camera.commands("jog").size > before) times += testScheduler.currentTime
        }
        val gaps = times.zipWithNext { a, b -> b - a }
        assertTrue(gaps.isNotEmpty() && gaps.all { it in 200..350 }, "gaps: $gaps")
    }

    @Test
    fun moderateSpeedChangesDuringAJogDoNotBrake() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        session.setJog(JogVector(0.8, 0.0))
        advanceTimeBy(500)
        session.setJog(JogVector(0.55, 0.0)) // the finger slides inward a little
        advanceTimeBy(1_000)
        val jogs = camera.commands("jog")
        assertTrue(jogs.isNotEmpty() && jogs.all { it["pan"]!!.jsonPrimitive.content == "0.8" }, "no brake, no restart: $jogs")
    }

    @Test
    fun firstJogWaitsForTheFingerToSettle() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        session.setJog(JogVector(0.2, 0.0)) // the finger is still sliding out
        advanceTimeBy(80)
        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(80)
        session.setJog(JogVector(0.9, 0.0))
        advanceTimeBy(300)
        assertEquals("0.9", camera.commands("jog").first()["pan"]!!.jsonPrimitive.content)
    }

    @Test
    fun aSlowLinkStillRenewsTheJogWellInsideTheLease() = runTest {
        val camera = FakeCamera().apply { latencyMs = 150 }
        val session = armed(camera)
        val times = mutableListOf<Long>()
        session.setJog(JogVector(0.5, 0.0))
        repeat(60) {
            val before = camera.commands("jog").size
            advanceTimeBy(25)
            if (camera.commands("jog").size > before) times += testScheduler.currentTime
        }
        val gaps = times.zipWithNext { a, b -> b - a }
        assertTrue(gaps.isNotEmpty() && gaps.all { it <= 300 }, "gaps: $gaps")
    }

    @Test
    fun lapsedJogLeaseResumesAfterTheBrakeWithoutANotice() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(200)
        // A late renewal: the 500 ms lease ran out, the camera is braking and calls the renewal a new jog.
        camera.expireJogLease()
        camera.scripted += Reply.State(409, camera.state("busy"))
        advanceTimeBy(300)
        assertEquals(null, session.state.value.notice, "a lapsed lease is not the user's error")
        camera.moving = false // brake finished
        val before = camera.commands("jog").size
        advanceTimeBy(1_000)
        val resumed = camera.commands("jog").drop(before)
        assertTrue(resumed.isNotEmpty() && resumed.all { it["pan"]!!.jsonPrimitive.content == "0.5" }, "jogs: $resumed")
        assertTrue(session.state.value.jogActive)
    }

    @Test
    fun timedOutMutationIsNotRetriedAndStateIsReadInstead() = runTest {
        val camera = FakeCamera()
        val session = session(camera)
        camera.scripted += Reply.Timeout
        assertFalse(session.send(Command.Arm))
        advanceTimeBy(3_000)
        assertEquals(1, camera.commands("arm").size, "arm must not be resent")
        assertEquals("GET", camera.ops[camera.ops.indexOf("arm") + 1])
        assertFalse(session.state.value.owned)
    }

    @Test
    fun timedOutJogIsNotResent() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        session.setJog(JogVector(1.0, 0.0))
        advanceTimeBy(200)
        val sent = camera.commands("jog").size
        camera.scripted += Reply.Timeout
        advanceTimeBy(300) // renewal times out
        assertEquals("GET", camera.ops.last())
        advanceTimeBy(1_000)
        assertEquals(sent + 1, camera.commands("jog").size, "finger still down, but no new jog until release")
        session.setJog(JogVector.Zero)
        advanceTimeBy(100)
        assertFalse(session.state.value.jogActive)
    }

    @Test
    fun stopNeedsNoSessionAndGoesOutWhileARequestIsInFlight() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        camera.latencyMs = 1_500
        advanceTimeBy(1_100) // a heartbeat is now in flight
        session.stop()
        runCurrent()
        assertEquals("""{"op":"stop"}""", camera.log.last())
        advanceTimeBy(2_000)
        assertTrue(session.state.value.device!!.stopped)
        assertFalse(session.state.value.owned)
    }

    @Test
    fun backgroundWhileArmedSendsStopAndStopsHeartbeats() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        advanceTimeBy(1_500)
        assertTrue(camera.ops.contains("heartbeat"))
        session.onBackground()
        runCurrent()
        assertEquals("stop", camera.ops.last())
        val after = camera.log.size
        advanceTimeBy(6_000)
        assertEquals(after, camera.log.size, "no requests after going to background")
        assertTrue(camera.stopped)
    }

    @Test
    fun backgroundWhileIdleSendsNothing() = runTest {
        val camera = FakeCamera()
        val session = session(camera)
        session.onBackground()
        advanceTimeBy(2_000)
        assertEquals(listOf("GET"), camera.ops)
    }

    @Test
    fun wrongTokenStopsTheSession() = runTest {
        val camera = object : dev.camx.remote.client.CamxTransport {
            var calls = 0
            override suspend fun readState(): Reply = Reply.Unauthorized.also { calls++ }
            override suspend fun command(body: String): Reply = Reply.Unauthorized.also { calls++ }
        }
        val session = CamxSession(camera, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        advanceTimeBy(3_000)
        assertEquals(Link.Unauthorized, session.state.value.link)
        assertEquals(1, camera.calls)
    }

    @Test
    fun rejectedCommandShowsAFriendlyNotice() = runTest {
        val camera = FakeCamera(referenced = false)
        val session = session(camera)
        assertFalse(session.send(Command.Arm))
        assertEquals("Set the reference first.", session.state.value.notice?.text)
    }
}
