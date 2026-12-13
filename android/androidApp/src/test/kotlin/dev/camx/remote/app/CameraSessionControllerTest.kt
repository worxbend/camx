package dev.camx.remote.app

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.client.Reply
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.session.Link
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CameraSessionControllerTest {

    private fun runControllerTest(
        initialForeground: Boolean = true,
        transportFactory: (FoundDevice, String) -> CamxTransport = { _, _ -> ScriptedTransport() },
        onClose: () -> Unit = {},
        createDispatcher: (TestCoroutineScheduler) -> TestDispatcher = ::StandardTestDispatcher,
        block: suspend TestScope.(ControllerHarness) -> Unit,
    ) = runTest {
        val dispatcher = createDispatcher(testScheduler)
        val parentScope = CoroutineScope(SupervisorJob() + dispatcher)
        var foreground = initialForeground
        var closeCount = 0
        val controller = CameraSessionController(
            parentScope = parentScope,
            transportFactory = transportFactory,
            clock = { testScheduler.currentTime },
            isForeground = { foreground },
            onClose = {
                closeCount++
                onClose()
            },
            sessionDispatcher = dispatcher,
            cleanupDispatcher = dispatcher,
        )
        try {
            block(
                ControllerHarness(
                    controller = controller,
                    setForeground = { foreground = it },
                    closeCount = { closeCount },
                ),
            )
        } finally {
            controller.clear()
            parentScope.cancel()
            runCurrent()
        }
    }

    private fun sampleDevice(
        id: String = "a1b2c3d4e5f6",
        name: String = "cam-1",
        host: String = "192.168.1.40",
    ): FoundDevice = FoundDevice(id, name, host, 80, "1.3.0", 0L)

    // --- SingleFlightJob ---

    @Test
    fun singleFlightJobCleansUpAfterSynchronousCompletionUnderStandardAndUnconfinedDispatchers() {
        assertSingleFlightSynchronousCleanup(::StandardTestDispatcher, runsSynchronously = false)
        assertSingleFlightSynchronousCleanup(::UnconfinedTestDispatcher, runsSynchronously = true)
    }

    private fun assertSingleFlightSynchronousCleanup(
        createDispatcher: (TestCoroutineScheduler) -> TestDispatcher,
        runsSynchronously: Boolean,
    ) = runTest {
        val scope = CoroutineScope(SupervisorJob() + createDispatcher(testScheduler))
        try {
            val slot = SingleFlightJob()
            var runs = 0

            slot.launchIfIdle(scope) { runs++ }
            if (runsSynchronously) {
                assertEquals(1, runs)
                assertFalse(slot.isActive, "unconfined synchronous completion must clear slot immediately")
            } else {
                assertTrue(slot.isActive)
                runCurrent()
                assertEquals(1, runs)
                assertFalse(slot.isActive)
            }

            slot.launchIfIdle(scope) { runs++ }
            runCurrent()
            assertEquals(2, runs)
            assertFalse(slot.isActive)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun singleFlightJobLaunchIfIdleIgnoresOverlappingCallsUntilActiveJobCompletes() {
        assertSingleFlightLaunchIfIdle(::StandardTestDispatcher)
        assertSingleFlightLaunchIfIdle(::UnconfinedTestDispatcher)
    }

    private fun assertSingleFlightLaunchIfIdle(
        createDispatcher: (TestCoroutineScheduler) -> TestDispatcher,
    ) = runTest {
        val scope = CoroutineScope(SupervisorJob() + createDispatcher(testScheduler))
        try {
            val slot = SingleFlightJob()
            val gate = CompletableDeferred<Unit>()
            var runs = 0

            slot.launchIfIdle(scope) {
                runs++
                gate.await()
            }
            runCurrent()
            assertTrue(slot.isActive)
            assertEquals(1, runs)

            // Overlapping call while active is ignored.
            slot.launchIfIdle(scope) { runs++ }
            runCurrent()
            assertEquals(1, runs)
            assertTrue(slot.isActive)

            gate.complete(Unit)
            runCurrent()
            assertFalse(slot.isActive)

            // Once idle, a new call executes.
            slot.launchIfIdle(scope) { runs++ }
            runCurrent()
            assertEquals(2, runs)
            assertFalse(slot.isActive)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun singleFlightJobReplaceCancelsPriorWithoutClearingReplacementSlot() {
        assertSingleFlightReplace(::StandardTestDispatcher)
        assertSingleFlightReplace(::UnconfinedTestDispatcher)
    }

    private fun assertSingleFlightReplace(
        createDispatcher: (TestCoroutineScheduler) -> TestDispatcher,
    ) = runTest {
        val scope = CoroutineScope(SupervisorJob() + createDispatcher(testScheduler))
        try {
            val slot = SingleFlightJob()
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            var firstCancelled = false
            var secondCancelled = false
            var thirdRan = false

            slot.launchIfIdle(scope) {
                try {
                    gate1.await()
                } catch (e: CancellationException) {
                    firstCancelled = true
                    throw e
                }
            }
            runCurrent()
            assertTrue(slot.isActive)

            slot.replace(scope) {
                try {
                    gate2.await()
                } catch (e: CancellationException) {
                    secondCancelled = true
                    throw e
                }
            }
            runCurrent()
            assertTrue(firstCancelled, "replace() must cancel the previous job")
            assertTrue(slot.isActive, "prior job's finally block must not clear replacement slot")

            slot.launchIfIdle(scope) { thirdRan = true }
            runCurrent()
            assertFalse(thirdRan, "slot must remain occupied by replacement job")

            slot.cancel()
            runCurrent()
            assertTrue(secondCancelled)
            assertFalse(slot.isActive)

            // Cancelling when already idle is a safe no-op.
            slot.cancel()
            assertFalse(slot.isActive)
        } finally {
            scope.cancel()
        }
    }

    // --- CameraSessionController foreground/background gating ---

    @Test
    fun openWhileBackgroundedDefersSessionStartAndDropsSendAndNudgeUntilForeground() {
        var readStateCalls = 0
        var commandCalls = 0
        val delegate = ScriptedTransport()
        val transport = object : CamxTransport {
            override suspend fun readState(): Reply {
                readStateCalls++
                return delegate.readState()
            }

            override suspend fun command(body: String): Reply {
                commandCalls++
                return delegate.command(body)
            }
        }
        val device = sampleDevice()

        runControllerTest(
            initialForeground = false,
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.controller.open(device, "tok")
            runCurrent()
            assertEquals(device, harness.controller.activeSession.value?.device)
            assertEquals(Link.Connecting, harness.controller.activeSession.value?.state?.link)
            assertEquals(0, readStateCalls, "session.start() must defer while backgrounded")

            harness.controller.send(Command.Arm)
            harness.controller.nudge(JogVector(0.5, 0.0))
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(0, readStateCalls)
            assertEquals(0, commandCalls, "send() and nudge() must drop while backgrounded")

            harness.setForeground(true)
            harness.controller.onForeground()
            runCurrent()
            assertTrue(readStateCalls >= 1, "onForeground() must start deferred session")
            assertEquals(Link.Online, harness.controller.activeSession.value?.state?.link)
            assertEquals(0, commandCalls, "previously dropped commands must not execute on foreground")

            harness.controller.send(Command.Arm)
            runCurrent()
            assertTrue(harness.controller.activeSession.value?.state?.owned == true)

            harness.controller.nudge(JogVector(0.5, 0.0))
            advanceTimeBy(200)
            assertTrue(harness.controller.activeSession.value?.state?.jogActive == true)
            advanceTimeBy(600)
            assertFalse(harness.controller.activeSession.value?.state?.jogActive == true)
        }
    }

    private fun gatedStopTransport(
        stopGate: CompletableDeferred<Reply>,
        events: MutableList<String>,
        tag: String = "stop",
        onStopStarted: () -> Unit = {},
    ): ScriptedTransport = ScriptedTransport().apply {
        onCommand = { body ->
            if (body.contains("\"stop\"")) {
                onStopStarted()
                events += "$tag-started"
                val reply = stopGate.await()
                events += "$tag-finished"
                reply
            } else {
                null
            }
        }
    }

    // --- Manual STOP followed by disconnect / onBackground / clear & repeated manual STOP ---

    @Test
    fun manualStopFollowedByDisconnectAvoidsDuplicateStopAndClearAwaitsIt() {
        val events = mutableListOf<String>()
        val stopGate = CompletableDeferred<Reply>()
        var stopRequests = 0
        val transport = gatedStopTransport(stopGate, events) { stopRequests++ }

        runControllerTest(
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.controller.open(sampleDevice(), "tok")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()

            harness.controller.stop()
            runCurrent()
            assertEquals(1, stopRequests)

            harness.controller.disconnect()
            runCurrent()
            assertEquals(1, stopRequests, "disconnect() must not send duplicate STOP")
            assertNull(harness.controller.activeSession.value)

            harness.controller.clear()
            runCurrent()
            assertEquals(1, stopRequests)
            assertEquals(0, harness.closeCount(), "onClose() must await in-flight manual STOP")

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(listOf("stop-started", "stop-finished", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun manualStopFollowedByBackgroundAvoidsDuplicateStopAndClearAwaitsIt() {
        val events = mutableListOf<String>()
        val stopGate = CompletableDeferred<Reply>()
        var stopRequests = 0
        val transport = gatedStopTransport(stopGate, events) { stopRequests++ }

        runControllerTest(
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.controller.open(sampleDevice(), "tok")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()

            harness.controller.stop()
            runCurrent()
            assertEquals(1, stopRequests)

            harness.controller.onBackground()
            runCurrent()
            assertEquals(1, stopRequests, "onBackground() must not duplicate in-flight manual STOP")

            harness.controller.clear()
            runCurrent()
            assertEquals(1, stopRequests)
            assertEquals(0, harness.closeCount())

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(listOf("stop-started", "stop-finished", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun manualStopFollowedByClearAwaitsInFlightStopWithoutDuplicate() {
        val events = mutableListOf<String>()
        val stopGate = CompletableDeferred<Reply>()
        var stopRequests = 0
        val transport = gatedStopTransport(stopGate, events) { stopRequests++ }

        runControllerTest(
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.controller.open(sampleDevice(), "tok")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()

            harness.controller.stop()
            runCurrent()
            harness.controller.clear()
            runCurrent()
            assertEquals(1, stopRequests, "clear() must not duplicate in-flight manual STOP")
            assertEquals(0, harness.closeCount())

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(listOf("stop-started", "stop-finished", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun repeatedManualStopTapsDispatchFreshStopsAndClearAwaitsBoth() {
        val stopGates = listOf(CompletableDeferred<Reply>(), CompletableDeferred<Reply>())
        var stopRequests = 0
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    val index = stopRequests++
                    stopGates[index].await()
                } else {
                    null
                }
            }
        }

        runControllerTest(transportFactory = { _, _ -> transport }) { harness ->
            harness.controller.open(sampleDevice(), "tok")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()

            harness.controller.stop()
            runCurrent()
            harness.controller.stop()
            runCurrent()
            assertEquals(2, stopRequests, "explicit repeated stop() taps must each dispatch a fresh STOP")

            harness.controller.clear()
            runCurrent()
            assertEquals(2, stopRequests)
            assertEquals(0, harness.closeCount())

            stopGates[0].complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(0, harness.closeCount(), "onClose() must wait until all in-flight STOPs finish")

            stopGates[1].complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(1, harness.closeCount())
        }
    }

    // --- onBackground edge cases ---

    @Test
    fun onBackgroundWhenDisarmedSendsNoStopAndDuplicateBackgroundDeduplicatesStop() {
        val stopGate = CompletableDeferred<Reply>()
        var stopRequests = 0
        var blockNextStop = false
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    stopRequests++
                    if (blockNextStop) stopGate.await() else null
                } else {
                    null
                }
            }
        }

        runControllerTest(transportFactory = { _, _ -> transport }) { harness ->
            harness.controller.open(sampleDevice(), "tok")
            runCurrent()
            assertEquals(Link.Online, harness.controller.activeSession.value?.state?.link)

            // Disarmed background must not emit STOP.
            harness.controller.onBackground()
            runCurrent()
            assertEquals(0, stopRequests, "onBackground() while disarmed must not send STOP")

            // Return to foreground, arm, and trigger duplicate onBackground() while STOP is in flight.
            harness.controller.onForeground()
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()
            assertTrue(harness.controller.activeSession.value?.state?.owned == true)

            blockNextStop = true
            harness.controller.onBackground()
            runCurrent()
            assertEquals(1, stopRequests)

            harness.controller.onBackground()
            runCurrent()
            assertEquals(1, stopRequests, "duplicate onBackground() while STOP is active must deduplicate")

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
        }
    }

    @Test
    fun onBackgroundCancelsActiveNudgeWithoutEmittingTrailingZeroJog() {
        val jogBodies = mutableListOf<String>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"jog\"")) jogBodies += body
                null
            }
        }

        runControllerTest(transportFactory = { _, _ -> transport }) { harness ->
            harness.controller.open(sampleDevice(), "tok")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()

            harness.controller.nudge(JogVector(0.5, 0.0))
            advanceTimeBy(200)
            assertTrue(harness.controller.activeSession.value?.state?.jogActive == true)
            assertTrue(jogBodies.isNotEmpty())

            harness.controller.onBackground()
            runCurrent()
            assertTrue(transport.stopped)
            val jogsAtBackground = jogBodies.size

            // Past the 700 ms NUDGE_MS deadline, the cancelled nudge must not emit JogVector.Zero.
            advanceTimeBy(800)
            assertEquals(jogsAtBackground, jogBodies.size)
        }
    }

    // --- Multi-session teardown, timeout cancellation, and post-clear idempotency ---

    @Test
    fun switchingArmedDeviceAToArmedDeviceBAndClearAwaitsBothStopsBeforeOnClose() {
        val events = mutableListOf<String>()
        val stopGateA = CompletableDeferred<Reply>()
        val stopGateB = CompletableDeferred<Reply>()
        val deviceA = sampleDevice(id = "aaaaaaaaaaaa", name = "cam-a", host = "192.168.1.10")
        val deviceB = sampleDevice(id = "bbbbbbbbbbbb", name = "cam-b", host = "192.168.1.20")
        val transportA = gatedStopTransport(stopGateA, events, tag = "stop-a")
        val transportB = gatedStopTransport(stopGateB, events, tag = "stop-b")

        runControllerTest(
            transportFactory = { device, _ -> if (device.key == deviceA.key) transportA else transportB },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.controller.open(deviceA, "tok-a")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()
            assertTrue(harness.controller.activeSession.value?.state?.owned == true)

            harness.controller.open(deviceB, "tok-b")
            runCurrent()
            assertEquals(listOf("stop-a-started"), events)
            harness.controller.send(Command.Arm)
            runCurrent()
            assertTrue(harness.controller.activeSession.value?.state?.owned == true)

            harness.controller.clear()
            runCurrent()
            assertEquals(listOf("stop-a-started", "stop-b-started"), events)
            assertEquals(0, harness.closeCount())

            stopGateA.complete(Reply.State(200, transportA.snapshot(stopped = true)))
            runCurrent()
            assertEquals(0, harness.closeCount(), "onClose() must still wait for device B's STOP")

            stopGateB.complete(Reply.State(200, transportB.snapshot(stopped = true)))
            runCurrent()
            assertEquals(
                listOf("stop-a-started", "stop-b-started", "stop-a-finished", "stop-b-finished", "onClose"),
                events,
            )
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun clearCancelsTimedOutStopsBeforeInvokingOnClose() {
        val events = mutableListOf<String>()
        val deviceA = sampleDevice(id = "aaaaaaaaaaaa", name = "cam-a", host = "192.168.1.10")
        val deviceB = sampleDevice(id = "bbbbbbbbbbbb", name = "cam-b", host = "192.168.1.20")
        fun hangingStopTransport(tag: String) = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    suspendCancellableCoroutine<Reply> { continuation ->
                        continuation.invokeOnCancellation {
                            events += "stop-$tag-cancelled"
                        }
                    }
                } else {
                    null
                }
            }
        }
        val transportA = hangingStopTransport("a")
        val transportB = hangingStopTransport("b")

        runControllerTest(
            transportFactory = { device, _ -> if (device.key == deviceA.key) transportA else transportB },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.controller.open(deviceA, "tok-a")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()

            harness.controller.open(deviceB, "tok-b")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()

            harness.controller.clear()
            runCurrent()
            assertTrue(events.isEmpty())

            advanceTimeBy(REQUEST_TIMEOUT_MS - 1L)
            runCurrent()
            assertTrue(events.isEmpty(), "stops must not cancel before REQUEST_TIMEOUT_MS")
            assertEquals(0, harness.closeCount())

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, harness.closeCount())
            assertEquals("onClose", events.last())
            assertEquals(setOf("stop-a-cancelled", "stop-b-cancelled"), events.dropLast(1).toSet())
        }
    }

    @Test
    fun clearIsIdempotentAndPostClearCallsAreNoOps() {
        var transportCreations = 0
        val transport = ScriptedTransport()

        runControllerTest(
            transportFactory = { _, _ ->
                transportCreations++
                transport
            },
        ) { harness ->
            val device = sampleDevice()
            harness.controller.open(device, "tok")
            runCurrent()
            harness.controller.send(Command.Arm)
            runCurrent()
            assertEquals(1, transportCreations)

            harness.controller.clear()
            runCurrent()
            assertEquals(1, harness.closeCount())
            assertNull(harness.controller.activeSession.value)

            // Repeated clear() and post-clear operations must be safe no-ops.
            harness.controller.clear()
            harness.controller.open(device, "tok-2")
            harness.controller.onForeground()
            harness.controller.send(Command.Arm)
            harness.controller.stop()
            harness.controller.jog(JogVector(0.5, 0.0))
            harness.controller.nudge(JogVector(0.5, 0.0))
            harness.controller.onBackground()
            harness.controller.disconnect()
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(1, harness.closeCount(), "onClose() must be invoked exactly once")
            assertEquals(1, transportCreations, "open() after clear() must not create a new transport")
            assertNull(harness.controller.activeSession.value)
        }
    }

    private data class ControllerHarness(
        val controller: CameraSessionController,
        val setForeground: (Boolean) -> Unit,
        val closeCount: () -> Int,
    )
}
