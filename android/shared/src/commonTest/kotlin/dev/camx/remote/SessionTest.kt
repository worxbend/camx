package dev.camx.remote

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.MAX_SEQ
import dev.camx.remote.session.CamxSession
import dev.camx.remote.session.Link
import dev.camx.remote.session.MSG_SEQ_EXHAUSTED
import dev.camx.remote.session.MSG_STOP_UNCONFIRMED
import dev.camx.remote.session.MSG_UNAUTHORIZED
import dev.camx.remote.session.Notice
import dev.camx.remote.session.SessionTiming
import dev.camx.remote.session.friendlyResult
import dev.camx.remote.session.msgCommandFailed
import dev.camx.remote.session.msgTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
}
