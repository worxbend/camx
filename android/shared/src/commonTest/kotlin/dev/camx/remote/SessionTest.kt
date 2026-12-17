package dev.camx.remote

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.MAX_COMMAND_BYTES
import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.MAX_SEQ
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.isValidPresetSlot
import dev.camx.remote.protocol.isValidSpeedScale
import dev.camx.remote.session.CamxSession
import dev.camx.remote.session.Link
import dev.camx.remote.session.MSG_INVALID_ADDRESS
import dev.camx.remote.session.MSG_NOT_OWNED
import dev.camx.remote.session.MSG_OFFLINE
import dev.camx.remote.session.MSG_SEQ_EXHAUSTED
import dev.camx.remote.session.MSG_STOP_UNCONFIRMED
import dev.camx.remote.session.MSG_UNAUTHORIZED
import dev.camx.remote.session.MSG_UNEXPECTED_REPLY
import dev.camx.remote.session.Notice
import dev.camx.remote.session.SessionTiming
import dev.camx.remote.session.friendlyResult
import dev.camx.remote.session.msgCommandFailed
import dev.camx.remote.session.msgTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionTest {
    private fun TestScope.session(
        camera: FakeCamera,
        timing: SessionTiming = SessionTiming(),
    ): CamxSession =
        CamxSession(camera, backgroundScope, now = { testScheduler.currentTime }, timing = timing).also {
            it.start()
            runCurrent()
        }

    /** Starts a session and arms it from this app; the log is cleared afterwards. */
    private suspend fun TestScope.armed(
        camera: FakeCamera,
        timing: SessionTiming = SessionTiming(),
    ): CamxSession {
        val session = session(camera, timing)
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
        assertEquals(77, arm.requireLong("epoch"))
        assertEquals(10, arm.requireLong("seq"))
    }

    @Test
    fun seqIncreasesAndEpochIsAdoptedFromEveryReply() = runTest {
        val camera = FakeCamera(epoch = 500, seq = 3)
        val session = session(camera)
        session.send(Command.Arm) // seq 4
        session.send(Command.Disarm) // seq 5, device rotates to epoch 501 / seq 0
        session.send(Command.Reference(0.0, 0.0)) // must use epoch 501, seq 1
        val sent = camera.commands().map { it.requireLong("epoch") to it.requireLong("seq") }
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
        assertTrue(jogs.all { it.requireString("pan") == "0.5" })
        assertEquals(0, camera.ops.count { it == "heartbeat" }, "jog renewals already feed the watchdog")
        session.setJog(JogVector.Zero) // finger lifted or drag cancelled
        advanceTimeBy(60)
        val last = camera.commands("jog").last()
        assertEquals("0.0", last.requireString("pan"))
        assertEquals("0.0", last.requireString("tilt"))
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
        assertTrue(jogs.isNotEmpty() && jogs.all { it.requireString("pan") == "0.8" }, "no brake, no restart: $jogs")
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
        assertEquals("0.9", camera.commands("jog").first().requireString("pan"))
    }

    @Test
    fun continuousDragStartsJogAfterJogSettleMaxMs() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        // Slide continuously every 80 ms (< jogSettleMs = 120 ms) so settle window never quiets.
        val vectors = listOf(0.2, 0.3, 0.4, 0.5, 0.6, 0.7)
        for (speed in vectors) {
            session.setJog(JogVector(speed, 0.0))
            advanceTimeBy(80)
        }
        val jogs = camera.commands("jog")
        assertTrue(jogs.isNotEmpty(), "jog must start once jogSettleMaxMs elapses despite continuous drag")
        assertTrue(session.state.value.jogActive)
    }

    @Test
    fun jogReaimPastThresholdBrakesWaitsForRestThenSendsNewVector() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        session.setJog(JogVector(0.8, 0.0))
        advanceTimeBy(200)
        assertTrue(session.state.value.jogActive)
        camera.log.clear()

        // Reverse direction by 1.6 (> reaimThreshold = 0.5).
        session.setJog(JogVector(-0.8, 0.0))
        advanceTimeBy(100)
        val brakeCmd = camera.commands("jog").first()
        assertEquals("0.0", brakeCmd.requireString("pan"), "re-aim must brake with zero jog first")
        assertTrue(camera.moving, "zero jog brakes with moving=true until axes come to rest")
        assertFalse(session.state.value.jogActive)

        // While braking, the new vector must wait rather than hitting 409 busy.
        advanceTimeBy(300)
        assertTrue(camera.commands("jog").none { it.requireString("pan") == "-0.8" })

        // Brake finishes: new direction starts automatically.
        camera.moving = false
        advanceTimeBy(300)
        assertTrue(camera.commands("jog").any { it.requireString("pan") == "-0.8" })
        assertTrue(session.state.value.jogActive)
    }

    /** Arms, runs [from] until active, then jumps straight to [to] (a flick across the dead zone between ticks). */
    private suspend fun TestScope.jogThenSwitch(camera: FakeCamera, from: JogVector, to: JogVector): CamxSession {
        val session = armed(camera)
        session.setJog(from)
        advanceTimeBy(200)
        assertTrue(session.state.value.jogActive)
        camera.log.clear()
        session.setJog(to)
        return session
    }

    @Test
    fun slowPanReversalBelowReaimThresholdStillBrakesAndReaims() = runTest {
        val camera = FakeCamera()
        // Chebyshev distance 0.4 < reaimThreshold 0.5, yet the direction is opposite.
        val session = jogThenSwitch(camera, JogVector(0.2, 0.0), JogVector(-0.2, 0.0))
        advanceTimeBy(300)
        assertFalse(session.state.value.jogActive)
        val first = camera.commands("jog").first()
        assertEquals("0.0", first.requireString("pan"), "reversal must brake first: $first")
        assertTrue(camera.commands("jog").none { it.requireString("pan") == "0.2" }, "old direction renewed")
        camera.moving = false
        advanceTimeBy(300)
        assertTrue(camera.commands("jog").any { it.requireString("pan") == "-0.2" })
        assertTrue(session.state.value.jogActive)
    }

    @Test
    fun slowTiltReversalBelowReaimThresholdStillBrakesAndReaims() = runTest {
        val camera = FakeCamera()
        val session = jogThenSwitch(camera, JogVector(0.05, -0.15), JogVector(0.05, 0.15))
        advanceTimeBy(300)
        val first = camera.commands("jog").first()
        assertEquals("0.0", first.requireString("tilt"), "reversal must brake first: $first")
        assertTrue(camera.commands("jog").none { it.requireString("tilt") == "-0.15" }, "old direction renewed")
        camera.moving = false
        advanceTimeBy(300)
        assertTrue(camera.commands("jog").any { it.requireString("tilt") == "0.15" })
        assertTrue(session.state.value.jogActive)
    }

    @Test
    fun slowSwitchToThePerpendicularAxisBrakesAndReaims() = runTest {
        val camera = FakeCamera()
        // Pan-only to tilt-only at 0.4: distance 0.4 < 0.5, but no shared axis remains.
        val session = jogThenSwitch(camera, JogVector(0.4, 0.0), JogVector(0.0, 0.4))
        advanceTimeBy(300)
        val first = camera.commands("jog").first()
        assertEquals("0.0", first.requireString("pan"), "axis switch must brake first: $first")
        assertTrue(camera.commands("jog").none { it.requireString("pan") == "0.4" }, "old axis renewed")
        camera.moving = false
        advanceTimeBy(300)
        assertTrue(
            camera.commands("jog").any { it.requireString("pan") == "0.0" && it.requireString("tilt") == "0.4" },
        )
        assertTrue(session.state.value.jogActive)
    }

    /** The renewed vector must change: brake to zero first, then (once idle) send [to]; [from] is never renewed. */
    private suspend fun TestScope.assertBrakesThenReaims(from: JogVector, to: JogVector) {
        fun JsonObject.isJog(vector: JogVector) =
            requireString("pan") == vector.pan.toString() && requireString("tilt") == vector.tilt.toString()

        val camera = FakeCamera()
        val session = jogThenSwitch(camera, from, to)
        advanceTimeBy(300)
        val jogs = camera.commands("jog")
        assertTrue(jogs.firstOrNull()?.isJog(JogVector.Zero) == true, "must brake first: $jogs")
        assertTrue(jogs.none { it.isJog(from) }, "old vector renewed: $jogs")
        camera.moving = false
        advanceTimeBy(300)
        assertTrue(camera.commands("jog").any { it.isJog(to) }, "new vector never sent: ${camera.commands("jog")}")
        assertTrue(session.state.value.jogActive)
    }

    @Test
    fun largeSameDirectionSlowdownBrakesAndReaims() = runTest {
        // Easing a full-speed drag for a precise approach must not keep renewing full speed.
        assertBrakesThenReaims(JogVector(1.0, 0.0), JogVector(0.3, 0.0))
    }

    @Test
    fun speedChangeExactlyAtReaimThresholdReaims() = runTest {
        // 1.0 - 0.5 is exactly SessionTiming.reaimThreshold (0.5) in binary: the threshold is inclusive.
        assertEquals(0.5, SessionTiming().reaimThreshold)
        assertBrakesThenReaims(JogVector(1.0, 0.0), JogVector(0.5, 0.0))
    }

    @Test
    fun addingAFastSecondAxisToARunningJogReaims() = runTest {
        assertBrakesThenReaims(JogVector(0.4, 0.0), JogVector(0.4, 0.6))
    }

    @Test
    fun smallDiagonalDriftSharingTheRunningAxisKeepsTheJog() = runTest {
        val camera = FakeCamera()
        // Same-sign drift onto a diagonal keeps pan in common and stays under the speed threshold.
        jogThenSwitch(camera, JogVector(0.4, 0.0), JogVector(0.25, 0.25))
        advanceTimeBy(1_000)
        val jogs = camera.commands("jog")
        assertTrue(
            jogs.isNotEmpty() && jogs.all { it.requireString("pan") == "0.4" && it.requireString("tilt") == "0.0" },
            "no brake, no restart: $jogs",
        )
    }

    @Test
    fun nonLapsed409JogBlocksUntilFingerReleaseAndRecovers() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        camera.scripted += Reply.State(409, camera.state("busy"))

        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(400)
        assertEquals(friendlyResult(FirmwareCode.Busy), session.state.value.notice?.text)
        assertFalse(session.state.value.jogActive)
        val sentWhileBlocked = camera.commands("jog").size
        assertEquals(1, sentWhileBlocked)

        // Holding finger down must not spam retries while blocked.
        advanceTimeBy(1_000)
        assertEquals(sentWhileBlocked, camera.commands("jog").size)

        // Lifting finger clears the block; a fresh drag succeeds.
        session.setJog(JogVector.Zero)
        advanceTimeBy(60)
        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(300)
        assertTrue(camera.commands("jog").size > sentWhileBlocked)
        assertTrue(session.state.value.jogActive)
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
        assertTrue(resumed.isNotEmpty() && resumed.all { it.requireString("pan") == "0.5" }, "jogs: $resumed")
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
        assertTrue(assertNotNull(session.state.value.device).stopped)
        assertFalse(session.state.value.owned)
    }

    @Test
    fun doubleStopIgnoresFirstLateReplyAndTriggersRefresh() = runTest {
        val camera = FakeCamera()
        val firstStopGate = CompletableDeferred<Reply>()
        var stopCalls = 0
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "stop") {
                    stopCalls++
                    if (stopCalls == 1) return firstStopGate.await()
                }
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))

        session.stop() // stop #1 suspended
        runCurrent()
        session.stop() // stop #2 completes immediately
        runCurrent()
        assertEquals(2, stopCalls)
        assertTrue(assertNotNull(session.state.value.device).stopped)

        camera.log.clear()
        // First STOP finishes late: must not overwrite newer state and must mark needsRefresh.
        firstStopGate.complete(Reply.Timeout)
        runCurrent()
        assertNull(session.state.value.notice, "stale first STOP failure must not post a notice")
        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull(), "overtaken STOP reply must trigger refresh")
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
    fun backgroundDuringJogSettleWindowSendsStopAndNeverSendsPendingJog() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        session.setJog(JogVector(0.6, 0.0))
        advanceTimeBy(40) // still inside 120 ms jogSettleMs window
        assertTrue(camera.commands("jog").isEmpty())
        assertTrue(session.needsEmergencyStop())

        session.onBackground()
        runCurrent()
        assertTrue(camera.stopped)
        assertTrue(camera.commands("jog").isEmpty())
        val after = camera.log.size
        advanceTimeBy(2_000)
        assertEquals(after, camera.log.size)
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
        val camera = object : CamxTransport {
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

    @Test
    fun postStopJogReplyDoesNotResurrectJogActive() = runTest {
        val camera = FakeCamera()
        val gate = CompletableDeferred<Reply>()
        var blockNextJog = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject["op"]?.jsonPrimitive?.content
                if (op == "jog" && blockNextJog) {
                    blockNextJog = false
                    return gate.await()
                }
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(200)
        assertTrue(session.state.value.jogActive)

        val preStopOkState = camera.state("ok")
        blockNextJog = true
        advanceTimeBy(250) // renewal is now suspended on gate

        session.stop()
        runCurrent()
        assertFalse(session.state.value.jogActive)
        assertTrue(session.state.value.device?.stopped == true)

        gate.complete(Reply.State(200, preStopOkState))
        runCurrent()
        assertFalse(session.state.value.jogActive, "post-STOP jog reply must not resurrect jogActive")
        assertFalse(session.state.value.owned)
        assertTrue(session.state.value.device?.stopped == true)
    }

    @Test
    fun preStopGetFailureDoesNotClobberOnlineLinkOrPostStaleNotice() = runTest {
        val camera = FakeCamera()
        val readGate = CompletableDeferred<Reply>()
        var blockNextRead = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply {
                if (blockNextRead) {
                    blockNextRead = false
                    return readGate.await()
                }
                return camera.readState()
            }

            override suspend fun command(body: String): Reply = camera.command(body)
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertEquals(Link.Online, session.state.value.link)

        blockNextRead = true
        advanceTimeBy(750) // poll GET is now in flight on readGate

        session.stopAndAwait()
        assertEquals(Link.Online, session.state.value.link)
        assertTrue(session.state.value.device?.stopped == true)

        readGate.complete(Reply.Timeout)
        runCurrent()
        assertEquals(Link.Online, session.state.value.link)
        assertNull(session.state.value.notice)
    }

    @Test
    fun queuedSendAbortsAfterStop() = runTest {
        val camera = FakeCamera()
        val gate = CompletableDeferred<Reply>()
        var blockNextCommand = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject["op"]?.jsonPrimitive?.content
                if (op == "heartbeat" && blockNextCommand) {
                    blockNextCommand = false
                    return gate.await()
                }
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        camera.log.clear()

        blockNextCommand = true
        advanceTimeBy(1_050) // heartbeat holds mutex on gate
        val queuedCenter = async { session.send(Command.Center) }
        runCurrent()

        session.stop()
        runCurrent()
        gate.complete(Reply.State(200, camera.state("ok")))
        assertFalse(queuedCenter.await())
        assertTrue(camera.commands("center").isEmpty(), "queued command must not execute after STOP")
    }

    @Test
    fun closeAbortsQueuedSendWithoutSendingCommand() = runTest {
        val camera = FakeCamera()
        val gate = CompletableDeferred<Reply>()
        var blockNextCommand = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject["op"]?.jsonPrimitive?.content
                if (op == "heartbeat" && blockNextCommand) {
                    blockNextCommand = false
                    return gate.await()
                }
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        camera.log.clear()

        blockNextCommand = true
        advanceTimeBy(1_050) // heartbeat holds mutex on gate
        val queuedCenter = async { session.send(Command.Center) }
        runCurrent()

        session.close()
        gate.complete(Reply.State(200, camera.state("ok")))
        assertFalse(queuedCenter.await())
        assertTrue(camera.commands("center").isEmpty(), "closed session must abort queued send()")
    }

    @Test
    fun unconfirmedStopTriggersImmediateRefresh() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        camera.scripted += Reply.Timeout

        session.stopAndAwait()
        assertEquals(MSG_STOP_UNCONFIRMED, session.state.value.notice?.text)
        camera.log.clear()

        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull(), "unconfirmed STOP must trigger state refresh")
    }

    @Test
    fun unconfirmedStopNoticeSurvivesTheLinkGoingOffline() = runTest {
        val camera = FakeCamera()
        var reachable = true
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = if (reachable) camera.readState() else Reply.Timeout
            override suspend fun command(body: String): Reply = if (reachable) camera.command(body) else Reply.Timeout
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        val notices = mutableListOf<Notice>()
        backgroundScope.launch { session.notices.collect { notices += it } }
        runCurrent()

        reachable = false // Wi-Fi drops; the user presses STOP
        session.stopAndAwait()
        advanceTimeBy(200) // the follow-up GET fails and the link goes offline

        assertEquals(Link.Offline, session.state.value.link)
        assertEquals(MSG_STOP_UNCONFIRMED, session.state.value.notice?.text)
        assertEquals(MSG_STOP_UNCONFIRMED, notices.last().text, "notices: $notices")
        assertTrue(notices.none { it.text == MSG_OFFLINE }, "offline advice must not replace the STOP warning")
        assertTrue(session.needsEmergencyStop())

        reachable = true // STOP pressed again and confirmed: ordinary offline advice is back afterwards
        session.stopAndAwait()
        reachable = false
        advanceTimeBy(1_000)
        assertEquals(MSG_OFFLINE, notices.last().text, "notices: $notices")
    }

    @Test
    fun commandRightAfterStopReReadsStateInsteadOfUsingThePreStopEpoch() = runTest {
        val camera = FakeCamera()
        val releaseStopReply = CompletableDeferred<Unit>()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val reply = camera.command(body)
                // The camera applied STOP (new epoch) but its reply is still on the way.
                if (Command.Stop.encode(null, null) == body) releaseStopReply.await()
                return reply
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        val notices = mutableListOf<Notice>()
        backgroundScope.launch { session.notices.collect { notices += it } }
        runCurrent()

        session.stop()
        runCurrent()
        assertTrue(camera.stopped)

        assertTrue(session.send(Command.Disarm), "Disarm right after STOP must use the post-STOP epoch")
        assertFalse(camera.armed)
        assertTrue(notices.none { it.text == friendlyResult(FirmwareCode.Stale) }, "notices: $notices")

        releaseStopReply.complete(Unit)
        runCurrent()
        assertEquals(false, session.state.value.device?.armed, "late STOP reply must not clobber the newer state")
        assertEquals(true, session.state.value.device?.stopped)
    }

    @Test
    fun lostStopReplyAfterAReadAlreadyShowsTheLatchRaisesNoFalseAlarm() = runTest {
        for (lostReply in listOf(Reply.Timeout, Reply.Failed("Connection reset", FailureKind.Network))) {
            val outcome = runStopWithLostReply(stopReachesCamera = true, lostReply = lostReply)

            assertTrue(outcome.notices.none { it.text == MSG_STOP_UNCONFIRMED }, "$lostReply: ${outcome.notices}")
            assertFalse(outcome.session.needsEmergencyStop(), "$lostReply: the latch was observed")
            assertEquals(true, outcome.session.state.value.device?.stopped)
        }
    }

    @Test
    fun observedLatchStaysConfirmedWhenALaterReadFailsBeforeTheLostStopReply() = runTest {
        val outcome = runStopWithLostReply(stopReachesCamera = true, failReadsAfterLatch = true)

        assertTrue(outcome.notices.none { it.text == MSG_STOP_UNCONFIRMED }, "notices: ${outcome.notices}")
        assertFalse(outcome.session.needsEmergencyStop(), "an offline blip must not un-confirm a seen latch")
    }

    @Test
    fun lostStopReplyWithoutAnObservedLatchStillWarns() = runTest {
        for (lostReply in listOf(Reply.Timeout, Reply.Failed("Connection reset", FailureKind.Network))) {
            val outcome = runStopWithLostReply(stopReachesCamera = false, lostReply = lostReply)

            assertEquals(MSG_STOP_UNCONFIRMED, outcome.notices.lastOrNull()?.text, "$lostReply: ${outcome.notices}")
            assertTrue(outcome.session.needsEmergencyStop(), "$lostReply: an unconfirmed STOP must stay pending")
        }
    }

    @Test
    fun lostStopReplyWithOnlyALatchSeenBeforeThisStopStillWarns() = runTest {
        // This phone last saw the camera latched; meanwhile another controller referenced, armed and moved it.
        val camera = FakeCamera()
        val session = armed(camera)
        session.stop()
        runCurrent()
        assertEquals(true, session.state.value.device?.stopped)
        val notices = mutableListOf<Notice>()
        backgroundScope.launch { session.notices.collect { notices += it } }
        runCurrent()

        camera.scripted += Reply.Timeout // no read happens between this STOP and its lost reply
        session.stop()
        runCurrent()

        assertEquals(MSG_STOP_UNCONFIRMED, notices.lastOrNull()?.text, "notices: $notices")
    }

    private class LostStopOutcome(val session: CamxSession, val notices: List<Notice>)

    /**
     * Arms, jogs, presses STOP, lets the loop read state while the STOP reply is in flight (optionally failing every
     * read after that one, past a poll), then loses the STOP reply as [lostReply].
     */
    private suspend fun TestScope.runStopWithLostReply(
        stopReachesCamera: Boolean,
        lostReply: Reply = Reply.Timeout,
        failReadsAfterLatch: Boolean = false,
    ): LostStopOutcome {
        val camera = FakeCamera()
        val stopReply = CompletableDeferred<Reply>()
        var failReads = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply =
                if (failReads) Reply.Failed("Offline", FailureKind.Network) else camera.readState()

            override suspend fun command(body: String): Reply {
                if (body != Command.Stop.encode(null, null)) return camera.command(body)
                if (stopReachesCamera) camera.command(body)
                return stopReply.await()
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(200)
        assertTrue(session.needsEmergencyStop())
        val notices = mutableListOf<Notice>()
        backgroundScope.launch { session.notices.collect { notices += it } }
        runCurrent()

        session.setJog(JogVector.Zero)
        session.stop()
        val timing = SessionTiming()
        advanceTimeBy(timing.tickMs * 2) // the loop re-reads state while the STOP reply is in flight
        if (failReadsAfterLatch) {
            assertEquals(true, session.state.value.device?.stopped, "the first post-STOP read saw the latch")
            failReads = true
            advanceTimeBy(timing.pollMs + timing.tickMs * 2) // the next poll fails: the link goes offline
            assertEquals(Link.Offline, session.state.value.link)
        }
        stopReply.complete(lostReply)
        runCurrent()
        return LostStopOutcome(session, notices)
    }

    @Test
    fun waitIdleDuringLongMoveStillSendsWatchdogHeartbeats() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        camera.moving = true
        assertTrue(session.send(Command.Heartbeat)) // session now observes device.moving == true
        camera.log.clear()
        session.setJog(JogVector(0.5, 0.0))

        advanceTimeBy(5_500)
        val beats = camera.ops.count { it == "heartbeat" }
        assertTrue(beats >= 4, "expected watchdog heartbeats during WaitIdle, got $beats (ops=${camera.ops})")
        assertTrue(camera.commands("jog").isEmpty(), "must not send jog while device is still moving")

        camera.moving = false
        advanceTimeBy(400)
        assertTrue(camera.commands("jog").isNotEmpty(), "jog should start once device is idle")
    }

    @Test
    fun cancellingInFlightSendClearsPendingOpAndRefreshes() = runTest {
        val camera = FakeCamera()
        val gate = CompletableDeferred<Reply>()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply = gate.await()
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        camera.log.clear()

        val job = launch { session.send(Command.Arm) }
        runCurrent()
        assertEquals(Command.Arm.op, session.state.value.pendingOp)

        job.cancel()
        runCurrent()
        assertNull(session.state.value.pendingOp)

        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull())
    }

    @Test
    fun sendAfterUnauthorizedRefreshKeepsUnauthorizedNotice() = runTest {
        var reads = 0
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = if (reads++ == 0) Reply.Timeout else Reply.Unauthorized
            override suspend fun command(body: String): Reply = Reply.Unauthorized
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertEquals(Link.Offline, session.state.value.link)

        // From Offline -> refresh returns Unauthorized: MSG_UNAUTHORIZED must not be overwritten by MSG_OFFLINE.
        assertFalse(session.send(Command.Arm))
        assertEquals(Link.Unauthorized, session.state.value.link)
        assertEquals(MSG_UNAUTHORIZED, session.state.value.notice?.text)
    }

    @Test
    fun timedOutSeqIsClearedAfterRefreshSoForeignControllerIsDetected() = runTest {
        val camera = FakeCamera()
        val session = armed(camera) // camera.seq == 1
        camera.scripted += Reply.Timeout
        assertFalse(session.send(Command.Center)) // attempted seq = 2, timed out before reaching camera

        advanceTimeBy(100) // refresh sees camera.seq == 1 (still owned), clears lastSentSeq
        assertTrue(session.state.value.owned)

        camera.seq = 2 // foreign controller later consumes seq 2
        advanceTimeBy(800)
        assertFalse(session.state.value.owned, "stale lastSentSeq must not mask a foreign controller")
    }

    @Test
    fun offlineBackoffAppliesAfterSlowTimeout() = runTest {
        var reads = 0
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply {
                reads++
                delay(2_000)
                return Reply.Timeout
            }

            override suspend fun command(body: String): Reply = Reply.Timeout
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        advanceTimeBy(2_050) // first read finishes at t=2000
        assertEquals(1, reads)

        advanceTimeBy(550) // t=2600, still inside 700 ms offline backoff from t=2000
        assertEquals(1, reads, "must wait pollMs after timeout completes")

        advanceTimeBy(250) // t=2850, past 2700 ms backoff
        assertEquals(2, reads)
    }

    @Test
    fun seqExhaustionDropsOwnershipAndNotifiesOnceWithoutSpam() = runTest {
        val camera = FakeCamera(seq = MAX_SEQ - 1)
        val session = armed(camera) // consumes MAX_SEQ
        val notices = mutableListOf<Notice>()
        val collector = backgroundScope.launch { session.notices.collect { notices += it } }
        runCurrent()

        advanceTimeBy(2_000) // heartbeat attempts after seq == MAX_SEQ
        assertFalse(session.state.value.owned)
        assertEquals(listOf(MSG_SEQ_EXHAUSTED), notices.map { it.text })
        assertTrue(camera.commands().isEmpty())
        collector.cancel()
    }

    @Test
    fun backgroundDuringInFlightArmSendsEmergencyStop() = runTest {
        val camera = FakeCamera()
        val armGate = CompletableDeferred<Reply>()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject["op"]?.jsonPrimitive?.content
                if (op == "arm") return armGate.await()
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()

        val armJob = async { session.send(Command.Arm) }
        runCurrent()
        assertTrue(session.needsEmergencyStop())

        session.onBackground()
        runCurrent()
        assertTrue(camera.stopped, "in-flight Arm must trigger STOP on background")

        armGate.complete(Reply.State(200, camera.state("ok").copy(armed = true, stopped = false)))
        assertFalse(armJob.await())
        assertFalse(session.state.value.owned)
    }

    @Test
    fun failedReplyUsesCommandFailedMessageAndNoticesDoNotReplay() = runTest {
        val camera = FakeCamera()
        val session = session(camera)
        val firstCollector = mutableListOf<Notice>()
        val job1 = backgroundScope.launch { session.notices.collect { firstCollector += it } }
        runCurrent()

        camera.scripted += Reply.Failed("Unexpected reply (HTTP 500)", FailureKind.UnexpectedStatus)
        assertFalse(session.send(Command.Arm))
        runCurrent()
        assertEquals(msgCommandFailed("arm"), session.state.value.notice?.text)
        assertEquals(listOf(msgCommandFailed("arm")), firstCollector.map { it.text })
        job1.cancel()

        val secondCollector = mutableListOf<Notice>()
        val job2 = backgroundScope.launch { session.notices.collect { secondCollector += it } }
        runCurrent()
        assertTrue(secondCollector.isEmpty(), "consumed one-shot notice must not replay")
        job2.cancel()
    }

    @Test
    fun fakeCameraEnforcesFirmwareContractPreconditions() = runTest {
        val camera = FakeCamera(epoch = 10, seq = 0, armed = false, referenced = false, stopped = true)
        // Arm while stopped returns 409 "stopped".
        val armStopped = camera.command(Command.Arm.encode(10, 1)) as Reply.State
        assertEquals(409, armStopped.httpStatus)
        assertEquals(FirmwareCode.Stopped, armStopped.state.resultCode)

        // Reference while disarmed clears stopped, sets referenced, updates pan/tilt, and rotates epoch.
        val refReply = camera.command(Command.Reference(12.5, -5.0).encode(10, 2)) as Reply.State
        assertTrue(refReply.accepted)
        assertTrue(refReply.state.referenced)
        assertFalse(refReply.state.stopped)
        assertEquals(12.5, refReply.state.pan.degrees)
        assertEquals(-5.0, refReply.state.tilt.degrees)
        assertEquals(11L, refReply.state.epoch)
        assertEquals(0L, refReply.state.seq)

        // Arm succeeds once referenced and not stopped.
        val armOk = camera.command(Command.Arm.encode(11, 1)) as Reply.State
        assertTrue(armOk.accepted)
        assertTrue(armOk.state.armed)

        // Reference while armed is rejected as busy.
        val refBusy = camera.command(Command.Reference(0.0, 0.0).encode(11, 2)) as Reply.State
        assertEquals(409, refBusy.httpStatus)
        assertEquals(FirmwareCode.Busy, refBusy.state.resultCode)

        // PresetSave while armed and at rest succeeds; PresetMove recalls it.
        val saveOk = camera.command(Command.PresetSave(0, "Desk").encode(11, 3)) as Reply.State
        assertTrue(saveOk.accepted)
        assertTrue(saveOk.state.presets[0].valid)
        assertEquals("Desk", saveOk.state.presets[0].name)
        assertTrue(camera.command(Command.Center.encode(11, 4)).let { it is Reply.State && it.accepted })
        assertEquals(0.0, camera.panDegrees)
        val recallOk = camera.command(Command.PresetMove(0).encode(11, 5)) as Reply.State
        assertTrue(recallOk.accepted)
        assertEquals(12.5, recallOk.state.pan.degrees)

        // Changing non-zero jog vector while jogging returns 409 busy; stop clears jog and moving.
        assertTrue((camera.command(Command.Jog(JogVector(0.5, 0.0)).encode(11, 6)) as Reply.State).accepted)
        val jogBusy = camera.command(Command.Jog(JogVector(-0.5, 0.0)).encode(11, 7)) as Reply.State
        assertEquals(409, jogBusy.httpStatus)
        assertEquals(FirmwareCode.Busy, jogBusy.state.resultCode)

        val stopOk = camera.command(Command.Stop.encode(null, null)) as Reply.State
        assertTrue(stopOk.accepted)
        assertTrue(stopOk.state.stopped)
        assertFalse(stopOk.state.moving)
        assertFalse(stopOk.state.jogging)
    }

    @Test
    fun sessionTimingValidationAndMessages() {
        assertFailsWith<IllegalArgumentException> { SessionTiming(tickMs = 0) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(pollMs = -1) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(heartbeatMs = 0) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(jogRenewMs = 0) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(jogSettleMs = -1) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(jogSettleMs = 200, jogSettleMaxMs = 100) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(idlePollMs = 0) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(reaimThreshold = 0.0) }
        assertFailsWith<IllegalArgumentException> { SessionTiming(reaimThreshold = Double.NaN) }
        assertEquals(0L, SessionTiming(jogSettleMs = 0, jogSettleMaxMs = 0).jogSettleMs)

        assertEquals(
            "No reply in 2 s. \"arm\" was not retried; reading the camera state.",
            msgTimeout("arm"),
        )
        assertEquals(
            "Motor timing fault. Disarm and set the reference again.",
            friendlyResult(FirmwareCode.TimingFault),
        )
        assertEquals(friendlyResult("timing_fault"), friendlyResult(FirmwareCode.TimingFault))
        assertEquals("Camera answered \"custom\".", friendlyResult("custom"))
    }

    @Test
    fun cancelledArmRetainsEmergencyStopUntilFreshStateOrStop() = runTest {
        val camera = FakeCamera()
        val armGate = CompletableDeferred<Reply>()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "arm") return armGate.await()
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()

        val armJob = launch { session.send(Command.Arm) }
        runCurrent()
        armJob.cancel()
        runCurrent()
        assertNull(session.state.value.pendingOp)
        assertTrue(session.needsEmergencyStop(), "cancelled Arm may have reached the device")

        // Fresh state adoption clears the unconfirmed-arm latch.
        advanceTimeBy(60)
        assertFalse(session.needsEmergencyStop())

        // Backgrounding before refresh must still send STOP for a cancelled Arm.
        val armJob2 = launch { session.send(Command.Arm) }
        runCurrent()
        armJob2.cancel()
        runCurrent()
        assertTrue(session.needsEmergencyStop())
        session.onBackground()
        runCurrent()
        assertTrue(camera.stopped)
        assertFalse(session.needsEmergencyStop())
    }

    @Test
    fun timedOutAndFailedArmRetainEmergencyStopUntilAdoptedOrStopped() = runTest {
        val camera = FakeCamera()
        var failReads = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply =
                if (failReads) Reply.Failed("Offline", FailureKind.Network) else camera.readState()

            override suspend fun command(body: String): Reply = camera.command(body)
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()

        // Timed-out Arm keeps needsEmergencyStop() true while reads fail, then clears on adoption.
        failReads = true
        camera.scripted += Reply.Timeout
        assertFalse(session.send(Command.Arm))
        assertTrue(session.needsEmergencyStop())
        advanceTimeBy(200)
        assertTrue(session.needsEmergencyStop(), "failed refresh must not clear unconfirmed Arm")

        failReads = false
        advanceTimeBy(800)
        assertEquals(Link.Online, session.state.value.link)
        assertFalse(session.needsEmergencyStop())

        // Failed Arm keeps needsEmergencyStop() true until STOP confirms.
        camera.scripted += Reply.Failed("Connection reset", FailureKind.Network)
        assertFalse(session.send(Command.Arm))
        assertTrue(session.needsEmergencyStop())

        session.stopAndAwait()
        assertTrue(camera.stopped)
        assertFalse(session.needsEmergencyStop())
    }

    @Test
    fun cancelledInFlightStopRetainsEmergencyStopForTeardown() = runTest {
        val camera = FakeCamera()
        val firstStopGate = CompletableDeferred<Reply>()
        var stopCalls = 0
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "stop" && ++stopCalls == 1) return firstStopGate.await()
                return camera.command(body)
            }
        }
        val sessionScope = CoroutineScope(coroutineContext + SupervisorJob())
        val session = CamxSession(transport, sessionScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))

        // Background launches stop() on sessionScope; cancelling sessionScope aborts it mid-flight.
        session.onBackground()
        runCurrent()
        assertEquals(1, stopCalls)
        sessionScope.cancel()
        runCurrent()
        assertTrue(session.needsEmergencyStop(), "aborted STOP must keep emergency-stop latch set")

        // Teardown recovery completes STOP on a surviving caller coroutine.
        session.stopAndAwait()
        assertEquals(2, stopCalls)
        assertTrue(camera.stopped)
        assertFalse(session.needsEmergencyStop())
    }

    @Test
    fun cancelledStopAndAwaitRetainsEmergencyStop() = runTest {
        val camera = FakeCamera()
        val firstStopGate = CompletableDeferred<Reply>()
        var stopCalls = 0
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "stop" && ++stopCalls == 1) return firstStopGate.await()
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))

        val stopJob = launch { session.stopAndAwait() }
        runCurrent()
        stopJob.cancel()
        runCurrent()
        assertTrue(session.needsEmergencyStop())

        session.stopAndAwait()
        assertTrue(camera.stopped)
        assertFalse(session.needsEmergencyStop())
    }

    @Test
    fun onlineToOfflineFastFailureBacksOffBlocksOfflineMutationsAndRefreshesBeforeSend() = runTest {
        val camera = FakeCamera()
        var failReads = false
        var offlineReadCount = 0
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply {
                if (failReads) {
                    offlineReadCount++
                    return Reply.Failed("No route to host", FailureKind.Network)
                }
                return camera.readState()
            }

            override suspend fun command(body: String): Reply = camera.command(body)
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        assertEquals(Link.Online, session.state.value.link)
        camera.log.clear()

        // Transition Online -> Offline on fast network error.
        failReads = true
        advanceTimeBy(750)
        assertEquals(Link.Offline, session.state.value.link)
        assertEquals(1, offlineReadCount)

        // While offline: enforce pollMs backoff (700 ms) and send zero heartbeat or jog POSTs.
        offlineReadCount = 0
        camera.log.clear()
        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(2_100)
        assertEquals(3, offlineReadCount, "expected strict pollMs backoff instead of 50 ms storm")
        assertTrue(camera.commands("heartbeat").isEmpty(), "must not send heartbeat while offline")
        assertTrue(camera.commands("jog").isEmpty(), "must not send jog while offline")

        // send() while offline refreshes first and does not send the mutation when still offline.
        session.setJog(JogVector.Zero)
        assertFalse(session.send(Command.Center))
        assertEquals(4, offlineReadCount)
        assertTrue(camera.commands("center").isEmpty())

        // Once reachable again, send() refreshes state before mutating.
        failReads = false
        camera.log.clear()
        assertTrue(session.send(Command.Center))
        assertEquals(listOf("GET", "center"), camera.ops)
    }

    @Test
    fun sendWhileUnauthorizedIssuesZeroHttpRequests() = runTest {
        var calls = 0
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = Reply.Unauthorized.also { calls++ }
            override suspend fun command(body: String): Reply = Reply.Unauthorized.also { calls++ }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertEquals(Link.Unauthorized, session.state.value.link)
        assertEquals(1, calls)

        assertFalse(session.send(Command.Arm))
        assertFalse(session.send(Command.Disarm))
        assertEquals(1, calls, "unauthorized session must not issue HTTP calls on send()")
    }

    @Test
    fun lateStopReplyAfterStartCannotClobberStateOrNotify() = runTest {
        val camera = FakeCamera()
        val gates = ArrayDeque<CompletableDeferred<Reply>>()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "stop" && gates.isNotEmpty()) return gates.removeFirst().await()
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))

        // Cycle 1: stale Timeout reply from prior lifecycle must not emit MSG_STOP_UNCONFIRMED.
        val timeoutGate = CompletableDeferred<Reply>()
        gates += timeoutGate
        session.onBackground()
        runCurrent()

        session.start()
        runCurrent()
        camera.log.clear()
        timeoutGate.complete(Reply.Timeout)
        runCurrent()
        assertNull(session.state.value.notice)
        assertFalse(assertNotNull(session.state.value.device).stopped)
        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull())

        // Cycle 2: stale Reply.State from prior lifecycle must not clobber fresh state.
        assertTrue(session.send(Command.Disarm))
        assertTrue(session.send(Command.Reference(0.0, 0.0)))
        assertTrue(session.send(Command.Arm))
        val staleStopped = camera.state("ok").copy(stopped = true, armed = false, epoch = camera.epoch + 1, seq = 0)
        val stateGate = CompletableDeferred<Reply>()
        gates += stateGate
        session.onBackground()
        runCurrent()

        session.start()
        runCurrent()
        assertFalse(assertNotNull(session.state.value.device).stopped)
        camera.log.clear()
        stateGate.complete(Reply.State(200, staleStopped))
        runCurrent()
        assertFalse(assertNotNull(session.state.value.device).stopped)
        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull())
    }

    @Test
    fun lateStopReplyAfterPostStopDisarmOrReferenceCannotClobberStateOrNotify() = runTest {
        val camera = FakeCamera()
        val gates = ArrayDeque<CompletableDeferred<Reply>>()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "stop" && gates.isNotEmpty()) return gates.removeFirst().await()
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))

        // STOP #1 stalls; user subsequently runs Disarm and Reference.
        val stateGate = CompletableDeferred<Reply>()
        gates += stateGate
        session.stop()
        runCurrent()
        val staleStopped = camera.state("ok").copy(stopped = true, armed = false, epoch = camera.epoch + 1, seq = 0)

        assertTrue(session.send(Command.Disarm))
        assertTrue(session.send(Command.Reference(15.0, -5.0)))
        val expectedEpoch = assertNotNull(session.state.value.device).epoch
        camera.log.clear()

        stateGate.complete(Reply.State(200, staleStopped))
        runCurrent()
        val device = assertNotNull(session.state.value.device)
        assertFalse(device.stopped, "late STOP reply must not roll back post-STOP Reference")
        assertEquals(expectedEpoch, device.epoch)
        assertEquals(15.0, device.pan.degrees)
        assertNull(session.state.value.notice)
        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull())

        // STOP #2 stalls and times out after a newer Disarm: must not post MSG_STOP_UNCONFIRMED.
        val timeoutGate = CompletableDeferred<Reply>()
        gates += timeoutGate
        session.stop()
        runCurrent()
        assertTrue(session.send(Command.Disarm))
        camera.log.clear()

        timeoutGate.complete(Reply.Timeout)
        runCurrent()
        assertNull(session.state.value.notice, "overtaken STOP timeout must not emit MSG_STOP_UNCONFIRMED")
        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull())
    }

    @Test
    fun fingerReleaseDuringInFlightTimedOutJogAllowsImmediateNextDrag() = runTest {
        val camera = FakeCamera()
        val jogGate = CompletableDeferred<Reply>()
        var blockFirstJog = true
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "jog" && blockFirstJog) {
                    blockFirstJog = false
                    return jogGate.await()
                }
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        camera.log.clear()

        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(160) // first jog is now suspended in flight (past 120 ms settle)
        assertFalse(blockFirstJog, "first jog must be in flight before finger release")
        session.setJog(JogVector.Zero) // user lifts finger before timeout arrives
        jogGate.complete(Reply.Timeout)
        runCurrent()
        advanceTimeBy(60) // refresh completes

        // Next fresh drag must start immediately without requiring a second release.
        session.setJog(JogVector(0.6, 0.0))
        advanceTimeBy(200)
        assertTrue(camera.commands("jog").any { it.requireString("pan") == "0.6" })
        assertTrue(session.state.value.jogActive)
    }

    @Test
    fun fingerReleaseDuringInFlight409JogAllowsImmediateNextDrag() = runTest {
        val camera = FakeCamera()
        val jogGate = CompletableDeferred<Reply>()
        var blockFirstJog = true
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "jog" && blockFirstJog) {
                    blockFirstJog = false
                    return jogGate.await()
                }
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        camera.log.clear()

        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(160) // first jog is now suspended in flight (past 120 ms settle)
        assertFalse(blockFirstJog, "first jog must be in flight before finger release")
        session.setJog(JogVector.Zero) // user lifts finger before 409 reply arrives
        jogGate.complete(Reply.State(409, camera.state("busy")))
        runCurrent()

        // Next fresh drag must start immediately without latching jogBlocked.
        session.setJog(JogVector(0.6, 0.0))
        advanceTimeBy(200)
        assertTrue(camera.commands("jog").any { it.requireString("pan") == "0.6" })
        assertTrue(session.state.value.jogActive)
    }

    @Test
    fun unownedMovementCommandsAreRejectedWithoutNetworkCalls() = runTest {
        val camera = FakeCamera(armed = true, referenced = true)
        val session = session(camera)
        assertFalse(session.state.value.owned)
        camera.log.clear()

        assertFalse(session.send(Command.Center))
        val centerNotice = assertNotNull(session.state.value.notice)
        assertEquals(MSG_NOT_OWNED, centerNotice.text)
        assertTrue(camera.commands().isEmpty())

        assertFalse(session.send(Command.PresetMove(0)))
        val presetNotice = assertNotNull(session.state.value.notice)
        assertEquals(MSG_NOT_OWNED, presetNotice.text)
        assertTrue(presetNotice.id > centerNotice.id)
        assertTrue(camera.commands().isEmpty())

        assertFalse(session.send(Command.Jog(JogVector(0.5, 0.0))))
        assertEquals(presetNotice.id, session.state.value.notice?.id, "unowned Jog drops silently without notice")
        assertFalse(session.state.value.jogActive)
        assertTrue(camera.commands().isEmpty())

        session.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(300)
        assertFalse(session.state.value.jogActive)
        assertTrue(camera.commands("jog").isEmpty())
    }

    @Test
    fun foreignControllerEpochRotationAndStaleRepliesDropOwnershipCorrectly() = runTest {
        // Epoch rotation observed on poll drops ownership.
        val epochCamera = FakeCamera()
        val epochSession = armed(epochCamera)
        epochCamera.epoch += 1
        epochCamera.seq = 0
        advanceTimeBy(800)
        assertFalse(epochSession.state.value.owned)
        assertEquals(epochCamera.epoch, epochSession.state.value.device?.epoch)

        // 409 stale on user mutation (Center) drops ownership and emits friendlyResult(Stale).
        val staleCenterCamera = FakeCamera()
        val staleCenterSession = armed(staleCenterCamera)
        staleCenterCamera.seq += 5
        assertFalse(staleCenterSession.send(Command.Center))
        assertFalse(staleCenterSession.state.value.owned)
        assertEquals(friendlyResult(FirmwareCode.Stale), staleCenterSession.state.value.notice?.text)

        // 409 stale on Heartbeat drops ownership silently without emitting a notice.
        val staleHeartbeatCamera = FakeCamera()
        val staleHeartbeatSession = armed(
            staleHeartbeatCamera,
            timing = SessionTiming(pollMs = 5_000, heartbeatMs = 500),
        )
        staleHeartbeatCamera.seq += 5
        advanceTimeBy(600)
        assertFalse(staleHeartbeatSession.state.value.owned)
        assertNull(staleHeartbeatSession.state.value.notice)
        assertEquals(1, staleHeartbeatCamera.commands("heartbeat").size)
    }

    @Test
    fun midSessionUnauthorizedOnMutationAndStopHaltsSession() = runTest {
        val mutationCamera = FakeCamera()
        val mutationSession = armed(mutationCamera)
        mutationCamera.scripted += Reply.Unauthorized
        assertFalse(mutationSession.send(Command.Center))
        assertEquals(Link.Unauthorized, mutationSession.state.value.link)
        assertFalse(mutationSession.state.value.owned)
        assertEquals(MSG_UNAUTHORIZED, mutationSession.state.value.notice?.text)
        val mutationCalls = mutationCamera.log.size
        advanceTimeBy(3_000)
        assertEquals(mutationCalls, mutationCamera.log.size)

        val stopCamera = FakeCamera()
        val stopSession = armed(stopCamera)
        stopCamera.scripted += Reply.Unauthorized
        stopSession.stopAndAwait()
        assertEquals(Link.Unauthorized, stopSession.state.value.link)
        assertFalse(stopSession.state.value.owned)
        assertEquals(MSG_UNAUTHORIZED, stopSession.state.value.notice?.text)
        val stopCalls = stopCamera.log.size
        advanceTimeBy(3_000)
        assertEquals(stopCalls, stopCamera.log.size)
    }

    @Test
    fun closeThenStartRestartsSessionWithoutAutoArming() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        assertTrue(camera.armed)
        assertTrue(session.state.value.owned)

        session.close()
        camera.log.clear()
        advanceTimeBy(3_000)
        assertTrue(camera.log.isEmpty())

        session.start()
        runCurrent()
        assertEquals(Link.Online, session.state.value.link)
        assertTrue(camera.armed)
        assertFalse(session.state.value.owned, "restarted session must never auto-arm")

        camera.log.clear()
        advanceTimeBy(3_000)
        assertTrue(camera.ops.isNotEmpty() && camera.ops.all { it == "GET" })
    }

    @Test
    fun offlineToOnlineRecoveryAndSendWhileOfflineNotice() = runTest {
        val camera = FakeCamera()
        var failReads = true
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply =
                if (failReads) Reply.Failed("No route to host", FailureKind.Network) else camera.readState()

            override suspend fun command(body: String): Reply = camera.command(body)
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        val notices = mutableListOf<Notice>()
        val collector = backgroundScope.launch { session.notices.collect { notices += it } }
        session.start()
        runCurrent()
        assertEquals(Link.Offline, session.state.value.link)
        assertEquals(listOf(MSG_OFFLINE), notices.map { it.text })

        // send() while already Offline refreshes, fails, and notifies MSG_OFFLINE again.
        assertFalse(session.send(Command.Arm))
        runCurrent()
        assertEquals(listOf(MSG_OFFLINE, MSG_OFFLINE), notices.map { it.text })
        assertTrue(camera.commands().isEmpty())

        // Periodic poll recovers Offline -> Online once camera becomes reachable.
        failReads = false
        advanceTimeBy(750)
        assertEquals(Link.Online, session.state.value.link)
        assertNotNull(session.state.value.device)
        assertTrue(session.send(Command.Arm))
        assertTrue(session.state.value.owned)
        collector.cancel()
    }

    @Test
    fun seqExhaustionRecoversViaStopReferenceAndArm() = runTest {
        // Armed exhaustion requires stop -> disarm -> reference -> arm.
        val armedCamera = FakeCamera(seq = MAX_SEQ - 1)
        val armedSession = armed(armedCamera)
        assertFalse(armedSession.send(Command.Center))
        assertFalse(armedSession.state.value.owned)
        assertEquals(MSG_SEQ_EXHAUSTED, armedSession.state.value.notice?.text)

        armedSession.stopAndAwait()
        assertTrue(armedSession.send(Command.Disarm))
        assertTrue(armedSession.send(Command.Reference(0.0, 0.0)))
        assertTrue(armedSession.send(Command.Arm))
        assertTrue(armedSession.state.value.owned)
        assertEquals(1L, armedCamera.seq)

        // Disarmed exhaustion recovers directly via stop -> reference -> arm.
        val disarmedCamera = FakeCamera(armed = false, seq = MAX_SEQ)
        val disarmedSession = session(disarmedCamera)
        assertFalse(disarmedSession.send(Command.Arm))
        assertEquals(MSG_SEQ_EXHAUSTED, disarmedSession.state.value.notice?.text)

        disarmedSession.stopAndAwait()
        assertTrue(disarmedSession.send(Command.Reference(0.0, 0.0)))
        assertTrue(disarmedSession.send(Command.Arm))
        assertTrue(disarmedSession.state.value.owned)
        assertEquals(1L, disarmedCamera.seq)
    }

    @Test
    fun cancelledStopAndAwaitPropagatesCancellationAndTriggersImmediateRefresh() = runTest {
        val camera = FakeCamera()
        val stopGate = CompletableDeferred<Reply>()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "stop") return stopGate.await()
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))
        camera.log.clear()

        val stopDeferred = async { session.stopAndAwait() }
        runCurrent()
        stopDeferred.cancel()
        assertFailsWith<CancellationException> { stopDeferred.await() }
        assertTrue(session.needsEmergencyStop())

        // Cancelled STOP must set needsRefresh so the next tick reads state immediately (< pollMs).
        advanceTimeBy(60)
        assertEquals("GET", camera.ops.firstOrNull())
    }

    @Test
    fun sendRejectsCommandStopWithIllegalArgumentException() = runTest {
        val camera = FakeCamera()
        val session = session(camera)
        camera.log.clear()
        assertFailsWith<IllegalArgumentException> { session.send(Command.Stop) }
        assertTrue(camera.commands().isEmpty())
    }

    @Test
    fun fakeCameraEnforcesStrictWireDialectAndMotionScales() = runTest {
        val camera = FakeCamera(epoch = 10, seq = 0)
        suspend fun assertInvalid(raw: String) {
            val reply = camera.command(raw) as Reply.State
            assertEquals(400, reply.httpStatus, "body=$raw")
            assertEquals(FirmwareCode.Invalid, reply.state.resultCode, "body=$raw")
        }

        // > 768 UTF-8 bytes
        assertInvalid("""{"op":"arm","epoch":10,"seq":1,"pad":"${"a".repeat(MAX_COMMAND_BYTES)}"}""")
        // > 24 fields
        val tooManyFields = (1..25).joinToString(",") { "\"k$it\":$it" }
        assertInvalid("""{"op":"arm",$tooManyFields}""")
        // Nested object / array / null
        assertInvalid("""{"op":"arm","epoch":10,"seq":1,"extra":{"nested":1}}""")
        assertInvalid("""{"op":"arm","epoch":10,"seq":1,"extra":[1,2]}""")
        assertInvalid("""{"op":"arm","epoch":10,"seq":1,"extra":null}""")
        // Backslash escape in string
        assertInvalid("""{"op":"preset_save","epoch":10,"seq":1,"slot":0,"name":"a\nb"}""")
        // Unknown key per op
        assertInvalid("""{"op":"arm","epoch":10,"seq":1,"unknown":1}""")
        assertInvalid("""{"op":"stop","unknown":1}""")
        // String-typed epoch/op fail before consuming seq.
        assertInvalid("""{"op":"arm","epoch":"10","seq":1}""")
        assertInvalid("""{"op":123,"epoch":10,"seq":1}""")
        assertEquals(0L, camera.seq, "pre-dispatch rejections must not advance seq")

        // Handler-level type rejections (string number, non-string name) return 400 invalid.
        assertInvalid("""{"op":"reference","epoch":10,"seq":1,"pan":"0","tilt":0}""")
        assertInvalid("""{"op":"preset_save","epoch":10,"seq":2,"slot":0,"name":42}""")

        // Motion validation & persistence
        assertInvalid("""{"op":"motion","epoch":10,"seq":3}""")
        assertInvalid("""{"op":"motion","epoch":10,"seq":4,"speed":"0.5"}""")
        val outOfRange = camera.command("""{"op":"motion","epoch":10,"seq":5,"speed":0.04,"accel":0.5}""") as Reply.State
        assertEquals(400, outOfRange.httpStatus)
        assertEquals(FirmwareCode.Range, outOfRange.state.resultCode)
        assertEquals(MotionScales(1.0, 1.0, 1.0), camera.motion)

        val updated = camera.command("""{"op":"motion","epoch":10,"seq":6,"speed":0.5,"accel":0.75,"jerk":0.25}""") as Reply.State
        assertTrue(updated.accepted)
        assertEquals(MotionScales(speed = 0.5, accel = 0.75, jerk = 0.25), updated.state.motion)
        val readBack = camera.readState() as Reply.State
        assertEquals(MotionScales(speed = 0.5, accel = 0.75, jerk = 0.25), readBack.state.motion)
    }

    @Test
    fun unconfirmedStopRetainsEmergencyStopOnArmedCameraUntilStoppedOrDisarmedAndNotOnDisarmedCamera() = runTest {
        // Armed camera: Timeout STOP retains needsEmergencyStop() across still-armed refreshes until retry STOP succeeds.
        val armedCamera = FakeCamera()
        val armedSession = armed(armedCamera)
        armedCamera.scripted += Reply.Timeout
        armedSession.stopAndAwait()
        assertEquals(MSG_STOP_UNCONFIRMED, armedSession.state.value.notice?.text)
        assertTrue(armedSession.needsEmergencyStop(), "unconfirmed STOP on armed camera must retain emergency stop")

        advanceTimeBy(60) // refresh observes camera is still armed and not stopped
        assertTrue(assertNotNull(armedSession.state.value.device).armed)
        assertTrue(armedSession.needsEmergencyStop(), "still-armed refresh must not clear stopPending")

        armedSession.stopAndAwait()
        assertTrue(armedCamera.stopped)
        assertFalse(armedSession.needsEmergencyStop())

        // Armed camera: Failed STOP retains needsEmergencyStop() until external disarm/stop is observed.
        val failedStopCamera = FakeCamera()
        val failedStopSession = armed(failedStopCamera)
        failedStopCamera.scripted += Reply.Failed("Connection reset", FailureKind.Network)
        failedStopSession.stopAndAwait()
        assertEquals(MSG_STOP_UNCONFIRMED, failedStopSession.state.value.notice?.text)
        assertTrue(failedStopSession.needsEmergencyStop())

        failedStopCamera.armed = false
        advanceTimeBy(60)
        assertFalse(failedStopSession.needsEmergencyStop(), "observed disarm must clear stopPending")

        // Armed camera: Unauthorized on retry STOP clears stopPending.
        val unauthCamera = FakeCamera()
        val unauthSession = armed(unauthCamera)
        unauthCamera.scripted += Reply.Timeout
        unauthSession.stopAndAwait()
        assertTrue(unauthSession.needsEmergencyStop())

        unauthCamera.scripted += Reply.Unauthorized
        unauthSession.stopAndAwait()
        assertEquals(Link.Unauthorized, unauthSession.state.value.link)
        assertFalse(unauthSession.needsEmergencyStop())

        // Already-disarmed camera: Timeout or Failed STOP notifies without latching stopPending.
        val disarmedCamera = FakeCamera(armed = false)
        val disarmedSession = session(disarmedCamera)
        assertFalse(disarmedSession.needsEmergencyStop())

        disarmedCamera.scripted += Reply.Timeout
        disarmedSession.stopAndAwait()
        assertEquals(MSG_STOP_UNCONFIRMED, disarmedSession.state.value.notice?.text)
        assertFalse(disarmedSession.needsEmergencyStop(), "disarmed STOP timeout must not latch stopPending")

        disarmedCamera.scripted += Reply.Failed("Network error", FailureKind.Network)
        disarmedSession.stopAndAwait()
        assertEquals(MSG_STOP_UNCONFIRMED, disarmedSession.state.value.notice?.text)
        assertFalse(disarmedSession.needsEmergencyStop(), "disarmed STOP failure must not latch stopPending")
    }

    @Test
    fun timedOutArmThatActuallyArmedRetainsEmergencyStopWithoutAutoOwning() = runTest {
        fun armingTimeoutTransport(camera: FakeCamera): CamxTransport = object : CamxTransport {
            var dropNextArm = true
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                val reply = camera.command(body)
                if (op == "arm" && dropNextArm) {
                    dropNextArm = false
                    return Reply.Timeout
                }
                return reply
            }
        }

        // 1. Timed-out Arm executes on camera: refresh keeps owned=false and needsEmergencyStop=true across polls.
        val camera = FakeCamera(epoch = 100, seq = 0, armed = false)
        val session = CamxSession(armingTimeoutTransport(camera), backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertFalse(session.send(Command.Arm))
        assertTrue(camera.armed)
        assertEquals(1L, camera.seq)
        assertFalse(session.state.value.owned)
        assertTrue(session.needsEmergencyStop())

        camera.log.clear()
        advanceTimeBy(60) // immediate refresh observes seq == lastSentSeq (1), armed == true
        assertEquals("GET", camera.ops.firstOrNull())
        assertFalse(session.state.value.owned, "timed-out Arm must never auto-own on refresh")
        assertTrue(session.needsEmergencyStop(), "executed timed-out Arm must retain emergency stop")

        // Subsequent periodic polls keep armUnconfirmed while epoch/seq are unchanged and send no heartbeats.
        advanceTimeBy(2_200)
        assertFalse(session.state.value.owned)
        assertTrue(session.needsEmergencyStop())
        assertTrue(camera.ops.all { it == "GET" }, "unowned session must not send heartbeats: ${camera.ops}")

        // Backgrounding sends STOP and clears the latch.
        session.onBackground()
        runCurrent()
        assertTrue(camera.stopped)
        assertFalse(session.needsEmergencyStop())

        // 2. Foreign seq advance clears retained armUnconfirmed.
        val foreignSeqCamera = FakeCamera(epoch = 200, seq = 0, armed = false)
        val foreignSeqSession = CamxSession(
            armingTimeoutTransport(foreignSeqCamera),
            backgroundScope,
            now = { testScheduler.currentTime },
        )
        foreignSeqSession.start()
        runCurrent()
        assertFalse(foreignSeqSession.send(Command.Arm))
        advanceTimeBy(60)
        assertTrue(foreignSeqSession.needsEmergencyStop())

        foreignSeqCamera.seq += 1 // another controller acted
        advanceTimeBy(750)
        assertFalse(foreignSeqSession.needsEmergencyStop())

        // 3. Epoch change clears retained armUnconfirmed.
        val epochChangeCamera = FakeCamera(epoch = 300, seq = 0, armed = false)
        val epochChangeSession = CamxSession(
            armingTimeoutTransport(epochChangeCamera),
            backgroundScope,
            now = { testScheduler.currentTime },
        )
        epochChangeSession.start()
        runCurrent()
        assertFalse(epochChangeSession.send(Command.Arm))
        advanceTimeBy(60)
        assertTrue(epochChangeSession.needsEmergencyStop())

        epochChangeCamera.epoch += 1
        advanceTimeBy(750)
        assertFalse(epochChangeSession.needsEmergencyStop())

        // 4. External disarm/stop and explicit Command.Arm clear retained armUnconfirmed.
        val disarmCamera = FakeCamera(epoch = 400, seq = 0, armed = false)
        val disarmSession = CamxSession(
            armingTimeoutTransport(disarmCamera),
            backgroundScope,
            now = { testScheduler.currentTime },
        )
        disarmSession.start()
        runCurrent()
        assertFalse(disarmSession.send(Command.Arm))
        advanceTimeBy(60)
        assertTrue(disarmSession.needsEmergencyStop())

        disarmCamera.armed = false
        advanceTimeBy(750)
        assertFalse(disarmSession.needsEmergencyStop())

        val retryArmCamera = FakeCamera(epoch = 500, seq = 0, armed = false)
        val retryArmSession = CamxSession(
            armingTimeoutTransport(retryArmCamera),
            backgroundScope,
            now = { testScheduler.currentTime },
        )
        retryArmSession.start()
        runCurrent()
        assertFalse(retryArmSession.send(Command.Arm))
        advanceTimeBy(60)
        assertTrue(retryArmSession.needsEmergencyStop())

        assertFalse(retryArmSession.send(Command.Arm)) // 409 busy because already armed
        assertFalse(retryArmSession.state.value.owned)
        assertFalse(retryArmSession.needsEmergencyStop())
    }

    @Test
    fun executedTimedOutMutationRetainsOwnershipViaLastSentSeqWhileForeignSeqDropsIt() = runTest {
        // Executed timed-out mutation: camera advances to lastSentSeq, refresh retains ownership.
        val camera = FakeCamera()
        var dropCenterReply = true
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                val reply = camera.command(body)
                if (op == "center" && dropCenterReply) {
                    dropCenterReply = false
                    return Reply.Timeout
                }
                return reply
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm)) // seq = 1
        assertEquals(1L, camera.seq)

        assertFalse(session.send(Command.Center)) // executed on camera (seq = 2), reply timed out
        assertEquals(2L, camera.seq)
        advanceTimeBy(60) // refresh sees next.seq == lastSentSeq == 2
        assertTrue(session.state.value.owned, "timed-out mutation that executed at lastSentSeq must retain ownership")

        // Foreign controller advances seq beyond lastSentSeq before refresh: ownership drops.
        val foreignCamera = FakeCamera()
        val foreignSession = armed(foreignCamera) // seq = 1
        foreignCamera.scripted += Reply.Timeout
        assertFalse(foreignSession.send(Command.Center)) // attempted seq = 2
        foreignCamera.seq = 3 // foreign controller consumed seq 3
        advanceTimeBy(60)
        assertFalse(foreignSession.state.value.owned, "foreign seq beyond lastSentSeq must drop ownership")
    }

    @Test
    fun pollObservedExternalStopOrDisarmDropsOwnershipAndJogActive() = runTest {
        val timing = SessionTiming(pollMs = 100, jogRenewMs = 500, heartbeatMs = 1_000)

        // External STOP observed on poll drops owned and jogActive.
        val stopCamera = FakeCamera()
        val stopSession = armed(stopCamera, timing)
        stopSession.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(200)
        assertTrue(stopSession.state.value.owned)
        assertTrue(stopSession.state.value.jogActive)

        stopCamera.stopped = true
        stopCamera.log.clear()
        advanceTimeBy(150)
        assertEquals("GET", stopCamera.ops.firstOrNull())
        assertFalse(stopSession.state.value.owned)
        assertFalse(stopSession.state.value.jogActive)

        // External disarm observed on poll drops owned and jogActive.
        val disarmCamera = FakeCamera()
        val disarmSession = armed(disarmCamera, timing)
        disarmSession.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(200)
        assertTrue(disarmSession.state.value.owned)
        assertTrue(disarmSession.state.value.jogActive)

        disarmCamera.armed = false
        disarmCamera.log.clear()
        advanceTimeBy(150)
        assertEquals("GET", disarmCamera.ops.firstOrNull())
        assertFalse(disarmSession.state.value.owned)
        assertFalse(disarmSession.state.value.jogActive)
    }

    @Test
    fun invalid400ReplyDoesNotDelayWatchdogHeartbeat() = runTest {
        val camera = FakeCamera()
        val session = armed(camera, SessionTiming(pollMs = 5_000, heartbeatMs = 1_000))
        // Armed at t=0; advance to t=800 ms and receive a 400 "invalid" reply.
        advanceTimeBy(800)
        assertTrue(camera.commands("heartbeat").isEmpty())

        camera.scripted += Reply.State(400, camera.state("invalid"))
        assertFalse(session.send(Command.Center))
        assertEquals(friendlyResult(FirmwareCode.Invalid), session.state.value.notice?.text)

        // Watchdog heartbeat must still fire by t=1_050 ms (not pushed out to t=1_800 ms).
        advanceTimeBy(250)
        assertEquals(1, camera.commands("heartbeat").size, "400 invalid must not reset lastMutationAt")
    }

    @Test
    fun refreshFailureKindMapsToSpecificOfflineMessages() = runTest {
        val cases = listOf(
            Reply.Failed("Corrupt body", FailureKind.InvalidPayload) to MSG_UNEXPECTED_REPLY,
            Reply.Failed("HTTP 500", FailureKind.UnexpectedStatus) to MSG_UNEXPECTED_REPLY,
            Reply.Failed("Bad URL", FailureKind.InvalidRequest) to MSG_INVALID_ADDRESS,
            Reply.Failed("No route", FailureKind.Network) to MSG_OFFLINE,
            Reply.Failed("Mystery", FailureKind.Unknown) to MSG_OFFLINE,
            Reply.Timeout to MSG_OFFLINE,
        )
        for ((reply, expectedMessage) in cases) {
            val transport = object : CamxTransport {
                override suspend fun readState(): Reply = reply
                override suspend fun command(body: String): Reply = reply
            }
            val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
            val notices = mutableListOf<Notice>()
            val collector = backgroundScope.launch { session.notices.collect { notices += it } }
            session.start()
            runCurrent()
            assertEquals(Link.Offline, session.state.value.link)
            assertEquals(expectedMessage, session.state.value.notice?.text, "initial refresh notice for $reply")
            assertEquals(listOf(expectedMessage), notices.map { it.text })

            // Sending while already offline re-emits the specific refresh failure message.
            assertFalse(session.send(Command.Arm))
            runCurrent()
            assertEquals(listOf(expectedMessage, expectedMessage), notices.map { it.text })
            collector.cancel()
        }
    }

    @Test
    fun noticeChannelDropsOldestAndPreservesNewestWhenOver64Accumulate() = runTest {
        val camera = FakeCamera(armed = true, referenced = true)
        val session = session(camera)
        assertFalse(session.state.value.owned)

        // Emit 70 notices with no active collector: 69 MSG_NOT_OWNED + 1 final MSG_STOP_UNCONFIRMED.
        repeat(69) {
            assertFalse(session.send(Command.Center))
        }
        camera.scripted += Reply.Timeout
        session.stopAndAwait()
        assertEquals(70L, session.state.value.notice?.id)
        assertEquals(MSG_STOP_UNCONFIRMED, session.state.value.notice?.text)

        val received = mutableListOf<Notice>()
        val collector = backgroundScope.launch { session.notices.collect { received += it } }
        runCurrent()
        collector.cancel()

        assertEquals(64, received.size, "buffered channel must retain 64 newest notices")
        assertEquals((7L..70L).toList(), received.map { it.id })
        assertEquals(MSG_STOP_UNCONFIRMED, received.last().text)
    }

    @Test
    fun failedBackgroundStopPreservesEmergencyStopAcrossStartWhenOfflineAndClearsOnReboot() = runTest {
        val camera = FakeCamera(epoch = 100, seq = 0)
        var failReads = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply =
                if (failReads) Reply.Failed("No route", FailureKind.Network) else camera.readState()

            override suspend fun command(body: String): Reply = camera.command(body)
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))

        // Background STOP fails while camera remains armed.
        camera.scripted += Reply.Timeout
        session.onBackground()
        runCurrent()
        assertTrue(session.needsEmergencyStop(), "failed background STOP must retain stopPending")

        // App restarts while camera is unreachable: start() must preserve stopPending.
        failReads = true
        session.start()
        runCurrent()
        assertEquals(Link.Offline, session.state.value.link)
        assertFalse(session.state.value.owned)
        assertTrue(session.needsEmergencyStop(), "start() must not clear stopPending before fresh state confirms")

        // Subsequent background/disconnect while offline still issues emergency STOP.
        camera.log.clear()
        session.onBackground()
        runCurrent()
        assertEquals(listOf("stop"), camera.ops)
        assertTrue(camera.stopped)
        assertFalse(session.needsEmergencyStop())

        // Separate check: after a failed STOP, observing a new epoch (e.g. camera reboot) clears stopPending.
        val rebootCamera = FakeCamera(epoch = 200, seq = 0)
        val rebootSession = armed(rebootCamera)
        rebootCamera.scripted += Reply.Failed("Network error", FailureKind.Network)
        rebootSession.stopAndAwait()
        assertTrue(rebootSession.needsEmergencyStop())

        rebootCamera.epoch = 201
        rebootCamera.seq = 0
        advanceTimeBy(60)
        assertFalse(rebootSession.needsEmergencyStop(), "epoch change must clear stale stopPending")
    }

    @Test
    fun inFlightBackgroundStopOvertakenByStartPreservesEmergencyStopAfterFailure() = runTest {
        val camera = FakeCamera(epoch = 100, seq = 0)
        val stopGate = CompletableDeferred<Reply>()
        var gateFirstStop = true
        var failReads = false
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply =
                if (failReads) Reply.Timeout else camera.readState()

            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                if (op == "stop" && gateFirstStop) {
                    gateFirstStop = false
                    return stopGate.await()
                }
                return camera.command(body)
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertTrue(session.send(Command.Arm))

        // Background STOP is suspended in flight.
        session.onBackground()
        runCurrent()
        assertFalse(gateFirstStop)
        assertTrue(session.needsEmergencyStop())

        // Foreground restart overtakes the in-flight STOP while reads fail. With the hazardous STOP still
        // unconfirmed, going offline repeats the STOP warning instead of generic Wi-Fi advice.
        failReads = true
        session.start()
        runCurrent()
        assertTrue(session.needsEmergencyStop())
        val noticeBeforeStaleStopReply = session.state.value.notice
        assertEquals(MSG_STOP_UNCONFIRMED, noticeBeforeStaleStopReply?.text)

        // Overtaken STOP fails: must keep stopPending latched without emitting stale STOP notice.
        stopGate.complete(Reply.Timeout)
        runCurrent()
        assertTrue(session.needsEmergencyStop(), "overtaken STOP failure must keep stopPending latched")
        assertEquals(noticeBeforeStaleStopReply, session.state.value.notice, "overtaken STOP must not notify")

        // Subsequent disconnect/background must still send emergency STOP.
        camera.log.clear()
        session.onBackground()
        runCurrent()
        assertEquals(listOf("stop"), camera.ops)
        assertTrue(camera.stopped)
        assertFalse(session.needsEmergencyStop())
    }

    @Test
    fun unconfirmedArmRetainsEmergencyStopAcrossNonArmCommandsAndStartAndClearsOnStaleOrEpochChange() = runTest {
        fun armingTimeoutTransport(
            camera: FakeCamera,
            shouldFailReads: () -> Boolean = { false },
        ): CamxTransport = object : CamxTransport {
            var dropNextArm = true
            override suspend fun readState(): Reply =
                if (shouldFailReads()) Reply.Timeout else camera.readState()

            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                val reply = camera.command(body)
                if (op == "arm" && dropNextArm) {
                    dropNextArm = false
                    return Reply.Timeout
                }
                return reply
            }
        }

        // 1. Non-Arm commands (Motion, PresetSave, PresetClear, rejected Disarm) retain armUnconfirmed.
        val camera = FakeCamera(epoch = 100, seq = 0, armed = false)
        val session = CamxSession(armingTimeoutTransport(camera), backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertFalse(session.send(Command.Arm)) // executed (seq=1, armed=true), reply timed out
        advanceTimeBy(60) // refresh confirms seq == 1, armed == true
        assertTrue(session.needsEmergencyStop())

        assertTrue(session.send(Command.Motion(0.5))) // seq=2
        assertEquals(0.5, assertNotNull(session.state.value.device).motion.speed)
        assertTrue(session.needsEmergencyStop(), "Motion must retain armUnconfirmed")

        assertTrue(session.send(Command.PresetSave(0, "Desk"))) // seq=3
        assertTrue(session.needsEmergencyStop(), "PresetSave must retain armUnconfirmed")

        assertTrue(session.send(Command.PresetClear(0))) // seq=4
        assertTrue(session.needsEmergencyStop(), "PresetClear must retain armUnconfirmed")

        // Rejected Disarm that consumes seq (409 storage) still keeps armUnconfirmed.
        camera.seq = 5
        camera.scripted += Reply.State(409, camera.state("storage"))
        assertFalse(session.send(Command.Disarm))
        assertTrue(session.needsEmergencyStop(), "rejected Disarm consuming seq must retain armUnconfirmed")

        // Rejected Disarm that does NOT consume seq (400 invalid, seq == previous.seq) still keeps armUnconfirmed.
        camera.scripted += Reply.State(400, camera.state("invalid"))
        assertFalse(session.send(Command.Disarm))
        assertTrue(session.needsEmergencyStop(), "rejected Disarm preserving previous.seq must retain armUnconfirmed")

        // Foreign controller advance -> 409 stale clears armUnconfirmed.
        camera.seq += 5
        assertFalse(session.send(Command.Motion(0.25)))
        assertFalse(session.needsEmergencyStop(), "409 stale must clear armUnconfirmed")

        // 2. Epoch change on a non-Arm command clears armUnconfirmed.
        val epochCamera = FakeCamera(epoch = 200, seq = 0, armed = false)
        val epochSession = CamxSession(armingTimeoutTransport(epochCamera), backgroundScope, now = { testScheduler.currentTime })
        epochSession.start()
        runCurrent()
        assertFalse(epochSession.send(Command.Arm))
        advanceTimeBy(60)
        assertTrue(epochSession.needsEmergencyStop())

        epochCamera.epoch = 201
        epochCamera.scripted += Reply.State(200, epochCamera.state("ok"))
        assertTrue(epochSession.send(Command.Motion(0.5)))
        assertFalse(epochSession.needsEmergencyStop(), "epoch change must clear armUnconfirmed")

        // 3. close() + start() right after timed-out Arm preserves armUnconfirmed and lastSentSeq.
        val restartCamera = FakeCamera(epoch = 300, seq = 0, armed = false)
        var failRestartReads = false
        val restartSession = CamxSession(
            armingTimeoutTransport(restartCamera) { failRestartReads },
            backgroundScope,
            now = { testScheduler.currentTime },
        )
        restartSession.start()
        runCurrent()
        assertFalse(restartSession.send(Command.Arm)) // executed (seq=1), timed out before refresh
        restartSession.close()

        failRestartReads = true
        restartSession.start()
        runCurrent()
        assertTrue(restartSession.needsEmergencyStop(), "start() while offline must preserve armUnconfirmed")

        failRestartReads = false
        advanceTimeBy(750) // refresh observes seq == preserved lastSentSeq (1)
        assertEquals(Link.Online, restartSession.state.value.link)
        assertTrue(restartSession.needsEmergencyStop(), "preserved lastSentSeq must keep armUnconfirmed across restart")
    }

    @Test
    fun startIsIdempotentWhileArmedAndOwned() = runTest {
        val camera = FakeCamera()
        val session = armed(camera)
        val snapshot = session.state.value

        session.start()
        runCurrent()

        assertEquals(snapshot, session.state.value)
        assertTrue(session.state.value.owned)
        assertTrue(camera.log.isEmpty(), "idempotent start() must not issue extra requests")
    }

    @Test
    fun stopAndCloseDuringSuspendedPreCommandRefreshAbortSend() = runTest {
        // 1. stop() arriving during suspended pre-command refresh() aborts send().
        val stopCamera = FakeCamera()
        val stopReadGate = CompletableDeferred<Reply>()
        var blockStopRead = false
        val stopTransport = object : CamxTransport {
            override suspend fun readState(): Reply =
                if (blockStopRead) {
                    blockStopRead = false
                    stopReadGate.await()
                } else {
                    stopCamera.readState()
                }

            override suspend fun command(body: String): Reply = stopCamera.command(body)
        }
        val stopSession = CamxSession(stopTransport, backgroundScope, now = { testScheduler.currentTime })
        stopSession.start()
        runCurrent()
        // Trigger needsRefresh = true via a failed command before sending the next command.
        stopCamera.scripted += Reply.Timeout
        assertFalse(stopSession.send(Command.Motion(0.5)))
        stopCamera.log.clear()

        blockStopRead = true
        val sendJob1 = async { stopSession.send(Command.Arm) }
        runCurrent() // send() is now suspended inside pre-command refresh()
        stopSession.stop()
        runCurrent()
        stopReadGate.complete(stopCamera.readState())
        assertFalse(sendJob1.await())
        assertTrue(stopCamera.commands("arm").isEmpty(), "STOP during pre-command refresh must abort send()")

        // 2. close() arriving during suspended pre-command refresh() aborts send().
        val closeCamera = FakeCamera()
        val closeReadGate = CompletableDeferred<Reply>()
        var blockCloseRead = false
        val closeTransport = object : CamxTransport {
            override suspend fun readState(): Reply =
                if (blockCloseRead) {
                    blockCloseRead = false
                    closeReadGate.await()
                } else {
                    closeCamera.readState()
                }

            override suspend fun command(body: String): Reply = closeCamera.command(body)
        }
        val closeSession = CamxSession(closeTransport, backgroundScope, now = { testScheduler.currentTime })
        closeSession.start()
        runCurrent()
        closeCamera.scripted += Reply.Timeout
        assertFalse(closeSession.send(Command.Motion(0.5)))
        closeCamera.log.clear()

        blockCloseRead = true
        val sendJob2 = async { closeSession.send(Command.Arm) }
        runCurrent() // send() is now suspended inside pre-command refresh()
        closeSession.close()
        closeReadGate.complete(closeCamera.readState())
        assertFalse(sendJob2.await())
        assertTrue(closeCamera.commands("arm").isEmpty(), "close() during pre-command refresh must abort send()")
    }

    @Test
    fun jogTrackerTapReleaseReaimCancelAndZeroBrakeFailureRecovery() = runTest {
        // 1. Tap and release within jogSettleMs sends zero jog commands.
        val tapCamera = FakeCamera()
        val tapSession = armed(tapCamera)
        tapSession.setJog(JogVector(0.6, 0.0))
        advanceTimeBy(60) // < 120 ms jogSettleMs
        tapSession.setJog(JogVector.Zero)
        advanceTimeBy(400)
        assertTrue(tapCamera.commands("jog").isEmpty(), "tap within settle window must not send jog")
        assertFalse(tapSession.state.value.jogActive)

        // 2. Releasing finger during re-aim WaitIdle cancels the pending new direction.
        val reaimCamera = FakeCamera()
        val reaimSession = armed(reaimCamera)
        reaimSession.setJog(JogVector(0.8, 0.0))
        advanceTimeBy(200)
        assertTrue(reaimSession.state.value.jogActive)
        reaimCamera.log.clear()

        reaimSession.setJog(JogVector(-0.8, 0.0)) // triggers zero-jog brake; camera.moving remains true
        advanceTimeBy(100)
        assertEquals("0.0", reaimCamera.commands("jog").first().requireString("pan"))
        assertTrue(reaimCamera.moving)

        reaimSession.setJog(JogVector.Zero) // release while waiting for idle
        reaimCamera.moving = false
        advanceTimeBy(400)
        assertTrue(reaimCamera.commands("jog").none { it.requireString("pan") == "-0.8" })
        assertFalse(reaimSession.state.value.jogActive)

        // 3. Zero-jog brake Timeout recovers without latching jogBlocked.
        val timeoutCamera = FakeCamera()
        val timeoutSession = armed(timeoutCamera)
        timeoutSession.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(200)
        assertTrue(timeoutSession.state.value.jogActive)

        timeoutCamera.scripted += Reply.Timeout
        timeoutSession.setJog(JogVector.Zero)
        advanceTimeBy(150) // zero-jog brake times out, refresh runs
        timeoutCamera.moving = false
        timeoutCamera.expireJogLease()
        timeoutCamera.moving = false
        timeoutCamera.log.clear()

        timeoutSession.setJog(JogVector(0.6, 0.0))
        advanceTimeBy(250)
        assertTrue(timeoutCamera.commands("jog").any { it.requireString("pan") == "0.6" })
        assertTrue(timeoutSession.state.value.jogActive)

        // 4. Zero-jog brake 409 stopped recovers cleanly after re-arm without latching jogBlocked.
        val stoppedCamera = FakeCamera()
        val stoppedSession = armed(stoppedCamera)
        stoppedSession.setJog(JogVector(0.5, 0.0))
        advanceTimeBy(200)
        assertTrue(stoppedSession.state.value.jogActive)

        stoppedCamera.stopped = true
        stoppedCamera.moving = false
        stoppedCamera.scripted += Reply.State(409, stoppedCamera.state("stopped"))
        stoppedSession.setJog(JogVector.Zero)
        advanceTimeBy(100)
        assertFalse(stoppedSession.state.value.jogActive)

        assertTrue(stoppedSession.send(Command.Disarm))
        assertTrue(stoppedSession.send(Command.Reference(0.0, 0.0)))
        assertTrue(stoppedSession.send(Command.Arm))
        stoppedCamera.log.clear()

        stoppedSession.setJog(JogVector(0.6, 0.0))
        advanceTimeBy(250)
        assertTrue(stoppedCamera.commands("jog").any { it.requireString("pan") == "0.6" })
        assertTrue(stoppedSession.state.value.jogActive)
    }

    @Test
    fun sendAcceptsV11CommandsWhileDisarmedAndPresetMoveWhileOwned() = runTest {
        val camera = FakeCamera(armed = false, referenced = true).apply {
            panDegrees = 15.0
            tiltDegrees = -5.0
        }
        val session = session(camera)
        assertFalse(session.state.value.owned)

        assertTrue(session.send(Command.Motion(0.4)))
        assertEquals(0.4, assertNotNull(session.state.value.device).motion.speed)

        assertTrue(session.send(Command.PresetSave(1, "Desk")))
        val saved = assertNotNull(session.state.value.device).presets[1]
        assertTrue(saved.valid)
        assertEquals("Desk", saved.name)
        assertEquals(15.0, saved.pan)
        assertEquals(-5.0, saved.tilt)

        assertTrue(session.send(Command.PresetSave(2, "Temp")))
        assertTrue(session.send(Command.PresetClear(2)))
        assertFalse(assertNotNull(session.state.value.device).presets[2].valid)

        // Arm to own session, move to center, then recall preset 1.
        assertTrue(session.send(Command.Arm))
        assertTrue(session.state.value.owned)
        assertTrue(session.send(Command.Center))
        assertEquals(0.0, assertNotNull(session.state.value.device).pan.degrees)

        assertTrue(session.send(Command.PresetMove(1)))
        val recalled = assertNotNull(session.state.value.device)
        assertEquals(15.0, recalled.pan.degrees)
        assertEquals(-5.0, recalled.tilt.degrees)
    }

    @Test
    fun validatesPresetSlotAndSpeedScaleBoundaries() {
        assertTrue(isValidPresetSlot(0))
        assertTrue(isValidPresetSlot(1))
        assertTrue(isValidPresetSlot(7))
        assertFalse(isValidPresetSlot(-1))
        assertFalse(isValidPresetSlot(8))
        assertFalse(isValidPresetSlot(Int.MIN_VALUE))
        assertFalse(isValidPresetSlot(Int.MAX_VALUE))

        assertTrue(isValidSpeedScale(SPEED_SCALE_MIN))
        assertTrue(isValidSpeedScale(0.5))
        assertTrue(isValidSpeedScale(SPEED_SCALE_MAX))
        assertFalse(isValidSpeedScale(0.0))
        assertFalse(isValidSpeedScale(-0.05))
        assertFalse(isValidSpeedScale(0.0499999))
        assertFalse(isValidSpeedScale(1.0000001))
        assertFalse(isValidSpeedScale(Double.NaN))
        assertFalse(isValidSpeedScale(Double.POSITIVE_INFINITY))
        assertFalse(isValidSpeedScale(Double.NEGATIVE_INFINITY))
    }

    private suspend fun TestScope.startUnconfirmedArmedSession(
        camera: FakeCamera,
        dropExecutedReply: (op: String) -> Reply? = { null },
    ): CamxSession {
        var dropInitialArm = true
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply = camera.readState()
            override suspend fun command(body: String): Reply {
                val op = Json.parseToJsonElement(body).jsonObject.requireString("op")
                val reply = camera.command(body)
                if (op == "arm" && dropInitialArm) {
                    dropInitialArm = false
                    return Reply.Timeout
                }
                return dropExecutedReply(op) ?: reply
            }
        }
        val session = CamxSession(transport, backgroundScope, now = { testScheduler.currentTime })
        session.start()
        runCurrent()
        assertFalse(session.send(Command.Arm))
        assertTrue(camera.armed)
        assertEquals(1L, camera.seq)
        advanceTimeBy(60)
        assertTrue(assertNotNull(session.state.value.device).armed)
        assertFalse(session.state.value.owned)
        assertTrue(session.needsEmergencyStop())
        return session
    }

    @Test
    fun unreachedTimedOutOrFailedDisarmAfterUnconfirmedArmRetainsEmergencyStop() = runTest {
        val failures = listOf(
            Reply.Timeout,
            Reply.Failed("Connection reset", FailureKind.Network),
        )
        for (failure in failures) {
            val camera = FakeCamera(epoch = 100, seq = 0, armed = false)
            val session = startUnconfirmedArmedSession(camera)

            camera.scripted += failure
            assertFalse(session.send(Command.Disarm))
            assertTrue(camera.armed)
            assertEquals(1L, camera.seq)

            advanceTimeBy(60) // recovery refresh sees camera still armed at previous.seq (1)
            assertFalse(session.state.value.owned)
            assertTrue(
                session.needsEmergencyStop(),
                "unreached Disarm ($failure) must retain armUnconfirmed across refresh",
            )

            camera.log.clear()
            session.onBackground()
            runCurrent()
            assertEquals(listOf("stop"), camera.ops)
            assertTrue(camera.stopped)
            assertFalse(session.needsEmergencyStop())
        }
    }

    @Test
    fun unreachedAndReachedTimedOutOrFailedMotionAfterUnconfirmedArmRetainsEmergencyStop() = runTest {
        // 1. Unreached timed-out and failed Motion retain armUnconfirmed across refresh.
        val unreachedFailures = listOf(
            Reply.Timeout,
            Reply.Failed("Connection reset", FailureKind.Network),
        )
        for (failure in unreachedFailures) {
            val camera = FakeCamera(epoch = 150, seq = 0, armed = false)
            val session = startUnconfirmedArmedSession(camera)

            camera.scripted += failure
            assertFalse(session.send(Command.Motion(0.5)))
            assertEquals(1L, camera.seq)

            advanceTimeBy(60) // recovery refresh observes seq == previous.seq (1), armed == true
            assertTrue(
                session.needsEmergencyStop(),
                "unreached Motion ($failure) must retain armUnconfirmed across refresh",
            )

            camera.log.clear()
            session.onBackground()
            runCurrent()
            assertEquals(listOf("stop"), camera.ops)
            assertTrue(camera.stopped)
            assertFalse(session.needsEmergencyStop())
        }

        // 2. Reached timed-out Motion advances camera to seq=2 and retains armUnconfirmed across refresh.
        val reachedCamera = FakeCamera(epoch = 160, seq = 0, armed = false)
        var dropMotionReply = true
        val reachedSession = startUnconfirmedArmedSession(reachedCamera) { op ->
            if (op == "motion" && dropMotionReply) {
                dropMotionReply = false
                Reply.Timeout
            } else {
                null
            }
        }

        assertFalse(reachedSession.send(Command.Motion(0.5)))
        assertEquals(2L, reachedCamera.seq)
        assertEquals(0.5, reachedCamera.motion.speed)

        advanceTimeBy(60) // recovery refresh observes seq == lastSentSeq (2), armed == true
        assertEquals(0.5, assertNotNull(reachedSession.state.value.device).motion.speed)
        assertFalse(reachedSession.state.value.owned)
        assertTrue(
            reachedSession.needsEmergencyStop(),
            "reached timed-out Motion at lastSentSeq must retain armUnconfirmed",
        )

        reachedCamera.log.clear()
        reachedSession.onBackground()
        runCurrent()
        assertEquals(listOf("stop"), reachedCamera.ops)
        assertTrue(reachedCamera.stopped)
        assertFalse(reachedSession.needsEmergencyStop())
    }

    @Test
    fun unconfirmedArmClearsOnReachedDisarmForeignSeqOrForeignInitialArm() = runTest {
        // 1. Reached timed-out Disarm disarms and rotates epoch -> recovery refresh clears armUnconfirmed.
        val disarmCamera = FakeCamera(epoch = 200, seq = 0, armed = false)
        var dropDisarmReply = true
        val disarmSession = startUnconfirmedArmedSession(disarmCamera) { op ->
            if (op == "disarm" && dropDisarmReply) {
                dropDisarmReply = false
                Reply.Timeout
            } else {
                null
            }
        }
        assertFalse(disarmSession.send(Command.Disarm))
        assertFalse(disarmCamera.armed)
        assertEquals(201L, disarmCamera.epoch)
        advanceTimeBy(60)
        assertFalse(disarmSession.needsEmergencyStop(), "reached Disarm must clear armUnconfirmed")

        // 2. Foreign controller advances seq past previous.seq (1) and lastSentSeq (2) -> clears armUnconfirmed.
        val foreignSeqCamera = FakeCamera(epoch = 300, seq = 0, armed = false)
        val foreignSeqSession = startUnconfirmedArmedSession(foreignSeqCamera)
        foreignSeqCamera.scripted += Reply.Timeout
        assertFalse(foreignSeqSession.send(Command.Motion(0.5))) // attempted seq=2, did not reach camera
        foreignSeqCamera.seq = 3 // foreign controller advanced past both previous.seq and lastSentSeq
        advanceTimeBy(60)
        assertFalse(foreignSeqSession.needsEmergencyStop(), "foreign seq advance must clear armUnconfirmed")

        // 3. Initial Arm (previous.armed == false) never reached camera and foreign controller armed at seq=2.
        val foreignArmCamera = FakeCamera(epoch = 400, seq = 0, armed = false)
        val foreignArmSession = session(foreignArmCamera)
        foreignArmCamera.scripted += Reply.Timeout
        assertFalse(foreignArmSession.send(Command.Arm)) // attempted seq=1, unreached
        assertTrue(foreignArmSession.needsEmergencyStop())
        foreignArmCamera.armed = true
        foreignArmCamera.seq = 2
        advanceTimeBy(60)
        assertFalse(
            foreignArmSession.needsEmergencyStop(),
            "foreign Arm at a different seq while previous.armed == false must clear armUnconfirmed",
        )

        // 4. Initial Arm (previous.armed == false) never reached camera and state reports armed at previous.seq (0).
        val sameSeqCamera = FakeCamera(epoch = 500, seq = 0, armed = false)
        val sameSeqSession = session(sameSeqCamera)
        sameSeqCamera.scripted += Reply.Timeout
        assertFalse(sameSeqSession.send(Command.Arm)) // attempted seq=1, unreached
        assertTrue(sameSeqSession.needsEmergencyStop())
        sameSeqCamera.armed = true // seq remains 0 == previous.seq, not lastSentSeq (1)
        advanceTimeBy(60)
        assertFalse(
            sameSeqSession.needsEmergencyStop(),
            "initial unconfirmed Arm with previous.armed == false must require exact lastSentSeq match",
        )
    }
}
