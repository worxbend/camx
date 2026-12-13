package dev.camx.remote.app

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import dev.camx.remote.app.ui.RemoteRouteState
import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.client.Reply
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.session.Link
import dev.camx.remote.session.friendlyResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CamxViewModelTest {
    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun runVmTest(
        initialSaved: List<Pair<String, Int>> = emptyList(),
        initialTokens: Map<String, String> = emptyMap(),
        savedCamerasOverride: SavedCameraRepository? = null,
        beaconProvider: () -> Flow<Datagram> = { MutableSharedFlow() },
        transportFactory: (FoundDevice, String) -> CamxTransport = { _, _ -> ScriptedTransport() },
        onClose: () -> Unit = {},
        createDispatcher: (TestCoroutineScheduler) -> TestDispatcher = ::StandardTestDispatcher,
        block: suspend TestScope.(VmHarness) -> Unit,
    ) = runTest {
        val dispatcher = createDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val tokens = FakeTokenRepository(initialTokens.toMutableMap())
        val saved = FakeSavedCameraRepository(initialSaved)
        val lifecycle = FakeLifecycle(Lifecycle.State.STARTED)
        val store = ViewModelStore()
        var closeCount = 0
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = CamxViewModel(
                tokenRepository = tokens,
                savedCameras = savedCamerasOverride ?: saved,
                beaconFlowProvider = beaconProvider,
                transportFactory = transportFactory,
                clock = { testScheduler.currentTime },
                processLifecycle = lifecycle,
                onClose = {
                    closeCount++
                    onClose()
                },
                cleanupDispatcher = dispatcher,
                defaultDispatcher = dispatcher,
                sessionDispatcher = dispatcher,
            ) as T
        }
        val vm = ViewModelProvider(store, factory)[CamxViewModel::class.java]
        runCurrent()
        try {
            block(VmHarness(vm, tokens, saved, lifecycle, store, closeCountProvider = { closeCount }))
        } finally {
            store.clear()
            runCurrent()
        }
    }

    private fun sampleBeacon(id: String, name: String, host: String): Datagram =
        Datagram(
            payload = """{"camx":1,"model":"CAMX Mini","name":"$name","id":"$id","fw":"camx-mini-1.3.0","api":1,"api_minor":1,"http":80}"""
                .encodeToByteArray(),
            sourceHost = host,
        )

    @Test
    fun hydratesAndReconcilesSavedCamerasAsSsot() = runVmTest(
        initialSaved = listOf("192.168.1.10" to 80, "192.168.1.20" to 8080),
    ) { harness ->
        assertEquals(
            listOf("ip:192.168.1.10:80", "ip:192.168.1.20:8080"),
            harness.vm.uiState.value.devices.map { it.key },
        )

        harness.saved.addresses.value = listOf("192.168.1.20" to 8080, "10.0.0.5" to 80)
        runCurrent()
        assertEquals(
            listOf("ip:192.168.1.20:8080", "ip:10.0.0.5:80"),
            harness.vm.uiState.value.devices.map { it.key },
        )
    }

    @Test
    fun discoveryCollectsExpiresAndStopsCleanly() {
        val beacons = MutableSharedFlow<Datagram>()
        runVmTest(beaconProvider = { beacons }) { harness ->
            harness.vm.startDiscovery()
            runCurrent()

            beacons.emit(Datagram("not-a-beacon".encodeToByteArray(), "192.168.1.99"))
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()
            assertEquals(listOf("cam-studio"), harness.vm.uiState.value.devices.map { it.name })

            // After 5 s of silence the expiry loop drops the discovered camera.
            advanceTimeBy(6_000)
            assertTrue(harness.vm.uiState.value.devices.isEmpty())

            harness.vm.stopDiscovery()
            runCurrent()
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()
            assertTrue(harness.vm.uiState.value.devices.isEmpty(), "stopped discovery must not collect beacons")
        }
    }

    @Test
    fun discoveryRecoversFromIoAndSecurityExceptionsAndRetries() {
        var attempt = 0
        val liveBeacons = MutableSharedFlow<Datagram>()
        val provider: () -> Flow<Datagram> = {
            when (++attempt) {
                1 -> flow { throw IOException("socket bind failed") }
                2 -> flow { throw SecurityException("multicast permission denied") }
                else -> liveBeacons
            }
        }
        runVmTest(beaconProvider = provider) { harness ->
            harness.vm.startDiscovery()
            runCurrent()
            assertNotNull(harness.vm.uiState.value.discoveryError)

            harness.vm.startDiscovery()
            runCurrent()
            assertNotNull(harness.vm.uiState.value.discoveryError)

            harness.vm.startDiscovery()
            runCurrent()
            assertNull(harness.vm.uiState.value.discoveryError)

            liveBeacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-retry", "192.168.1.41"))
            runCurrent()
            assertEquals(listOf("cam-retry"), harness.vm.uiState.value.devices.map { it.name })
        }
    }

    @Test
    fun addManualAndForgetValidatePersistAndHandleStorageErrors() = runVmTest { harness ->
        val messages = mutableListOf<String>()
        val collector = backgroundScope.launch {
            harness.vm.effects.collect { effect ->
                if (effect is CamxUiEffect.ShowMessage) messages += effect.text
            }
        }
        runCurrent()

        assertFalse(harness.vm.addManual("not-an-ip"))
        assertTrue(harness.vm.addManual("192.168.1.50:8080"))
        runCurrent()

        assertEquals(listOf("192.168.1.50" to 8080), harness.saved.addresses.value)
        assertEquals("ip:192.168.1.50:8080", harness.vm.uiState.value.tokenRequest?.key)

        val manualDevice = harness.vm.uiState.value.devices.single()
        harness.tokens.tokens[manualDevice.key] = "saved-token"
        harness.vm.forget(manualDevice)
        runCurrent()

        assertTrue(harness.saved.addresses.value.isEmpty())
        assertTrue(harness.vm.uiState.value.devices.isEmpty())
        assertNull(harness.vm.uiState.value.tokenRequest)
        assertNull(harness.tokens.tokens[manualDevice.key])

        // Non-manual devices are ignored by forget().
        val discovered = FoundDevice("a1b2c3d4e5f6", "cam", "192.168.1.2", 80, "1.3.0", lastSeenMs = 100L)
        harness.tokens.tokens[discovered.key] = "keep-me"
        harness.vm.forget(discovered)
        runCurrent()
        assertEquals("keep-me", harness.tokens.tokens[discovered.key])

        // Save IOException emits a user-visible message without crashing.
        harness.saved.failNextAdd = IOException("disk full")
        assertTrue(harness.vm.addManual("10.0.0.8"))
        runCurrent()
        assertTrue(messages.any { it.contains("Could not save camera") })
        collector.cancel()
    }

    @Test
    fun connectSubmitTokenAndRapidTapCancellationBehaveDeterministically() {
        val deviceA = FoundDevice("aaaaaaaaaaaa", "cam-a", "192.168.1.10", 80, "1.3.0", 10L)
        val deviceB = FoundDevice("bbbbbbbbbbbb", "cam-b", "192.168.1.20", 80, "1.3.0", 10L)
        val gateA = CompletableDeferred<String?>()

        runVmTest(initialTokens = mapOf(deviceB.key to "token-b")) { harness ->
            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()

            // Rapid tap: connect(A) suspends on token lookup, connect(B) cancels connect(A).
            harness.tokens.deferredGet[deviceA.key] = gateA
            harness.vm.connect(deviceA)
            runCurrent()
            harness.vm.connect(deviceB)
            runCurrent()
            gateA.complete("token-a")
            runCurrent()
            assertEquals(deviceB, harness.vm.uiState.value.activeDevice)

            // Rejects invalid token without closing tokenRequest or saving it.
            harness.vm.requestToken(deviceA)
            assertEquals(deviceA, harness.vm.uiState.value.tokenRequest)
            harness.vm.submitToken(deviceA, "bad token\r\n")
            runCurrent()
            assertEquals(deviceA, harness.vm.uiState.value.tokenRequest)
            assertNull(harness.tokens.tokens[deviceA.key])
            assertTrue(messages.any { it.contains("printable ASCII") })

            // Valid token saves, clears dialog, and opens session for deviceA.
            harness.vm.submitToken(deviceA, "valid-token-a")
            runCurrent()
            assertNull(harness.vm.uiState.value.tokenRequest)
            assertEquals("valid-token-a", harness.tokens.tokens[deviceA.key])
            assertEquals(deviceA, harness.vm.uiState.value.activeDevice)
            assertEquals(Link.Online, harness.vm.uiState.value.sessionState?.link)

            harness.vm.dismissToken()
            assertNull(harness.vm.uiState.value.tokenRequest)
            collector.cancel()
        }
    }

    @Test
    fun disconnectAndBackgroundCancelInFlightSendAndSendEmergencyStop() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.uiState.value.sessionState?.owned == true)

            // Block the next command (Center) and trigger processLifecycle onStop.
            val centerGate = CompletableDeferred<Reply>()
            var centerCancelled = false
            transport.onCommand = { body ->
                if (body.contains("\"center\"")) {
                    try {
                        centerGate.await()
                    } catch (e: CancellationException) {
                        centerCancelled = true
                        throw e
                    }
                } else {
                    null
                }
            }
            harness.vm.send(Command.Center)
            runCurrent()
            assertEquals("center", harness.vm.uiState.value.sessionState?.pendingOp)

            harness.lifecycle.moveToStop()
            runCurrent()
            assertTrue(centerCancelled, "backgrounding must cancel in-flight send()")
            assertTrue(transport.stopped, "backgrounding while armed must send emergency STOP")

            // Return to foreground: session restarts and command scope is re-established.
            transport.onCommand = null
            transport.stopped = false
            harness.lifecycle.moveToStart()
            runCurrent()
            assertEquals(Link.Online, harness.vm.uiState.value.sessionState?.link)
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.uiState.value.sessionState?.owned == true)

            // Disconnect cancels in-flight send, issues STOP, and clears UI state.
            val disconnectGate = CompletableDeferred<Reply>()
            var disconnectCancelled = false
            transport.onCommand = { body ->
                if (body.contains("\"center\"")) {
                    try {
                        disconnectGate.await()
                    } catch (e: CancellationException) {
                        disconnectCancelled = true
                        throw e
                    }
                } else {
                    null
                }
            }
            harness.vm.send(Command.Center)
            runCurrent()
            harness.vm.disconnect()
            runCurrent()

            assertTrue(disconnectCancelled, "disconnect must cancel in-flight send()")
            assertTrue(transport.stopped, "disconnect while armed must send STOP")
            assertNull(harness.vm.uiState.value.activeDevice)
            assertNull(harness.vm.uiState.value.sessionState)
        }
    }

    @Test
    fun overlappingNudgeAndActiveDragCancelOldNudgeWithoutZeroingActiveMotion() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            // First nudge starts; 300 ms later, user takes over with an active drag -> first nudge must NOT zero it at 700 ms.
            harness.vm.nudge(JogVector(0.5, 0.0))
            advanceTimeBy(300)
            assertTrue(harness.vm.uiState.value.sessionState?.jogActive == true)
            harness.vm.jog(JogVector(0.7, 0.0))
            advanceTimeBy(600) // past the original 700 ms nudge deadline

            assertTrue(
                harness.vm.uiState.value.sessionState?.jogActive == true,
                "cancelled nudge must not zero out an active user drag",
            )

            // Release drag, finish brake, then verify overlapping nudges extend cleanly without early zeroing.
            harness.vm.jog(JogVector.Zero)
            advanceTimeBy(100)
            transport.moving = false
            advanceTimeBy(200)
            assertFalse(harness.vm.uiState.value.sessionState?.jogActive == true)

            harness.vm.nudge(JogVector(0.4, 0.0))
            advanceTimeBy(400)
            assertTrue(harness.vm.uiState.value.sessionState?.jogActive == true)
            harness.vm.nudge(JogVector(0.4, 0.0)) // cancels first nudge before its 700 ms zero
            advanceTimeBy(400) // t=800 from first nudge, t=400 from second -> still active
            assertTrue(harness.vm.uiState.value.sessionState?.jogActive == true)

            advanceTimeBy(400) // past second nudge's 700 ms -> zeroed
            assertFalse(harness.vm.uiState.value.sessionState?.jogActive == true)
        }
    }

    @Test
    fun onClearedSendsBoundedEmergencyStopBeforeOnCloseWhenArmed() {
        val events = mutableListOf<String>()
        val stopGate = CompletableDeferred<Reply>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    events += "stop-started"
                    val reply = stopGate.await()
                    events += "stop-finished"
                    reply
                } else {
                    null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.uiState.value.sessionState?.owned == true)
            assertEquals(1, harness.lifecycle.observerCount)

            harness.store.clear()
            runCurrent()

            assertEquals(0, harness.lifecycle.observerCount, "onCleared must unregister process lifecycle observer")
            assertEquals(listOf("stop-started"), events)
            assertEquals(0, harness.closeCount(), "onClose must wait until emergency STOP finishes or times out")

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(listOf("stop-started", "stop-finished", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun onClearedInvokesOnCloseImmediatelyWhenIdle() = runVmTest { harness ->
        assertEquals(1, harness.lifecycle.observerCount)
        harness.store.clear()
        runCurrent()
        assertEquals(0, harness.lifecycle.observerCount)
        assertEquals(1, harness.closeCount())
    }

    @Test
    fun inFlightArmDuringOnStopSendsEmergencyStopUnderImmediateDispatcher() {
        val armGate = CompletableDeferred<Reply>()
        var armCancelled = false
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"arm\"")) {
                    try {
                        armGate.await()
                    } catch (e: CancellationException) {
                        armCancelled = true
                        throw e
                    }
                } else {
                    null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
            createDispatcher = ::UnconfinedTestDispatcher,
        ) { harness ->
            harness.vm.connect(device)
            harness.vm.send(Command.Arm)
            assertEquals("arm", harness.vm.uiState.value.sessionState?.pendingOp)

            harness.lifecycle.moveToStop()

            assertTrue(armCancelled, "onStop must cancel in-flight Arm")
            assertTrue(transport.stopped, "onStop during in-flight Arm must still send emergency STOP")
        }
    }

    @Test
    fun inFlightArmDuringDisconnectSendsEmergencyStopUnderImmediateDispatcher() {
        val armGate = CompletableDeferred<Reply>()
        var armCancelled = false
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"arm\"")) {
                    try {
                        armGate.await()
                    } catch (e: CancellationException) {
                        armCancelled = true
                        throw e
                    }
                } else {
                    null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
            createDispatcher = ::UnconfinedTestDispatcher,
        ) { harness ->
            harness.vm.connect(device)
            harness.vm.send(Command.Arm)
            assertEquals("arm", harness.vm.uiState.value.sessionState?.pendingOp)

            harness.vm.disconnect()

            assertTrue(armCancelled, "disconnect must cancel in-flight Arm")
            assertTrue(transport.stopped, "disconnect during in-flight Arm must still send emergency STOP")
            assertNull(harness.vm.uiState.value.activeDevice)
            assertNull(harness.vm.uiState.value.sessionState)
        }
    }

    @Test
    fun inFlightArmDuringClearSendsEmergencyStopBeforeOnCloseUnderImmediateDispatcher() {
        val armGate = CompletableDeferred<Reply>()
        val stopGate = CompletableDeferred<Reply>()
        var armCancelled = false
        var stopStarted = false
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                when {
                    body.contains("\"arm\"") -> {
                        try {
                            armGate.await()
                        } catch (e: CancellationException) {
                            armCancelled = true
                            throw e
                        }
                    }
                    body.contains("\"stop\"") -> {
                        stopStarted = true
                        stopGate.await()
                    }
                    else -> null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
            createDispatcher = ::UnconfinedTestDispatcher,
        ) { harness ->
            harness.vm.connect(device)
            harness.vm.send(Command.Arm)
            assertEquals("arm", harness.vm.uiState.value.sessionState?.pendingOp)

            harness.store.clear()

            assertTrue(armCancelled, "clear must cancel in-flight Arm")
            assertTrue(stopStarted, "clear during in-flight Arm must send emergency STOP")
            assertEquals(0, harness.closeCount(), "onClose must wait until STOP finishes")

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun onStopThenClearAwaitsInFlightStopWithoutDuplicateBeforeOnClose() {
        val events = mutableListOf<String>()
        val stopGate = CompletableDeferred<Reply>()
        var stopRequests = 0
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    stopRequests++
                    events += "stop-started"
                    val reply = stopGate.await()
                    events += "stop-finished"
                    reply
                } else {
                    null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            harness.lifecycle.moveToStop()
            runCurrent()
            assertEquals(1, stopRequests)
            assertEquals(listOf("stop-started"), events)

            harness.store.clear()
            runCurrent()
            assertEquals(1, stopRequests, "clear must await the already-in-flight STOP rather than duplicating it")
            assertEquals(0, harness.lifecycle.observerCount)
            assertEquals(0, harness.closeCount(), "onClose must wait for in-flight background STOP")

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(listOf("stop-started", "stop-finished", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun disconnectThenClearAwaitsInFlightStopBeforeOnClose() {
        val events = mutableListOf<String>()
        val stopGate = CompletableDeferred<Reply>()
        var stopRequests = 0
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    stopRequests++
                    events += "stop-started"
                    val reply = stopGate.await()
                    events += "stop-finished"
                    reply
                } else {
                    null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            harness.vm.disconnect()
            runCurrent()
            assertEquals(1, stopRequests)
            assertNull(harness.vm.uiState.value.activeDevice)

            harness.store.clear()
            runCurrent()
            assertEquals(0, harness.closeCount(), "onClose must wait for in-flight disconnect STOP")

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(listOf("stop-started", "stop-finished", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun disconnectThenClearBoundsHangingStopWaitToRequestTimeout() {
        val hangingStop = CompletableDeferred<Reply>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) hangingStop.await() else null
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            harness.vm.disconnect()
            runCurrent()
            harness.store.clear()
            runCurrent()
            assertEquals(0, harness.closeCount())

            advanceTimeBy(REQUEST_TIMEOUT_MS - 1L)
            runCurrent()
            assertEquals(0, harness.closeCount(), "onClose must not run before REQUEST_TIMEOUT_MS")

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, harness.closeCount(), "onClose must run once REQUEST_TIMEOUT_MS elapses")
        }
    }

    @Test
    fun clearConfinesSessionToSessionDispatcherAndRunsOnCloseOnCleanupDispatcher() = runBlocking {
        val sessionThread = AtomicReference<Thread?>()
        val cleanupThread = AtomicReference<Thread?>()
        val sessionDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "camx-session-thread").apply {
                isDaemon = true
                sessionThread.set(this)
            }
        }.asCoroutineDispatcher()
        val cleanupDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "camx-cleanup-thread").apply {
                isDaemon = true
                cleanupThread.set(this)
            }
        }.asCoroutineDispatcher()

        try {
            Dispatchers.setMain(sessionDispatcher)
            val transportThreads = CopyOnWriteArrayList<Thread>()
            val stopThreads = CopyOnWriteArrayList<Thread>()
            val closeThreads = CopyOnWriteArrayList<Thread>()
            val closeDone = CompletableDeferred<Unit>()
            val delegate = ScriptedTransport()
            val recordingTransport = object : CamxTransport {
                override suspend fun readState(): Reply {
                    transportThreads += Thread.currentThread()
                    return delegate.readState()
                }

                override suspend fun command(body: String): Reply {
                    val current = Thread.currentThread()
                    transportThreads += current
                    if (body.contains("\"stop\"")) {
                        stopThreads += current
                    }
                    return delegate.command(body)
                }
            }
            val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
            val tokens = FakeTokenRepository(mutableMapOf(device.key to "valid-token"))
            val saved = FakeSavedCameraRepository()
            val lifecycle = FakeLifecycle(Lifecycle.State.STARTED)
            val store = ViewModelStore()
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = CamxViewModel(
                    tokenRepository = tokens,
                    savedCameras = saved,
                    beaconFlowProvider = { MutableSharedFlow() },
                    transportFactory = { _, _ -> recordingTransport },
                    clock = { System.currentTimeMillis() },
                    processLifecycle = lifecycle,
                    onClose = {
                        closeThreads += Thread.currentThread()
                        closeDone.complete(Unit)
                    },
                    cleanupDispatcher = cleanupDispatcher,
                    defaultDispatcher = sessionDispatcher,
                    sessionDispatcher = sessionDispatcher,
                ) as T
            }

            withContext(sessionDispatcher) {
                val vm = ViewModelProvider(store, factory)[CamxViewModel::class.java]
                vm.connect(device)
                withTimeout(5_000L) {
                    vm.uiState.first { it.sessionState?.link == Link.Online }
                }
                vm.send(Command.Arm)
                withTimeout(5_000L) {
                    vm.uiState.first { it.sessionState?.owned == true }
                }
                store.clear()
            }

            withTimeout(5_000L) {
                closeDone.await()
            }

            val expectedSessionThread = assertNotNull(sessionThread.get())
            val expectedCleanupThread = assertNotNull(cleanupThread.get())
            assertTrue(stopThreads.isNotEmpty(), "emergency STOP must execute during clear()")
            assertTrue(
                transportThreads.all { it === expectedSessionThread },
                "CamxSession must stay confined to sessionDispatcher, saw: ${transportThreads.map(Thread::getName)}",
            )
            assertTrue(
                transportThreads.none { it === expectedCleanupThread },
                "CamxSession must never touch cleanupDispatcher",
            )
            assertEquals(listOf(expectedCleanupThread), closeThreads)
        } finally {
            Dispatchers.resetMain()
            sessionDispatcher.close()
            cleanupDispatcher.close()
        }
    }

    @Test
    fun onClearedBoundsHangingStopWaitToRequestTimeoutWhenArmed() {
        val hangingStop = CompletableDeferred<Reply>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) hangingStop.await() else null
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.uiState.value.sessionState?.owned == true)

            harness.store.clear()
            runCurrent()
            assertEquals(0, harness.closeCount())

            advanceTimeBy(REQUEST_TIMEOUT_MS - 1L)
            runCurrent()
            assertEquals(0, harness.closeCount(), "onClose must not run before REQUEST_TIMEOUT_MS")

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, harness.closeCount(), "onClose must run once REQUEST_TIMEOUT_MS elapses")
        }
    }

    @Test
    fun storageIoExceptionsEmitMessagesAndPreserveSafeFallbacks() {
        val manual = FoundDevice.manual("192.168.1.50", 8080)
        val discovered = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialSaved = listOf("192.168.1.50" to 8080),
            initialTokens = mapOf(
                manual.key to "saved-manual-token",
                discovered.key to "bad token with space",
            ),
        ) { harness ->
            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()

            // forget() failing savedCameras.remove must keep token and emit message.
            harness.saved.failNextRemove = IOException("disk full")
            harness.vm.forget(manual)
            runCurrent()
            assertEquals("saved-manual-token", harness.tokens.tokens[manual.key])
            assertEquals(listOf("192.168.1.50" to 8080), harness.saved.addresses.value)
            assertTrue(messages.any { it == "Could not remove saved camera." })

            // forget() failing tokenRepository.remove removes camera and emits token message.
            harness.tokens.failNextRemove = IOException("keystore locked")
            harness.vm.forget(manual)
            runCurrent()
            assertTrue(harness.saved.addresses.value.isEmpty())
            assertTrue(messages.any { it == "Could not remove saved API token." })

            // connect() with an invalid stored token prompts for token without opening a session.
            harness.vm.connect(discovered)
            runCurrent()
            assertEquals(discovered, harness.vm.uiState.value.tokenRequest)
            assertNull(harness.vm.uiState.value.activeDevice)
            harness.vm.dismissToken()

            // connect() failing tokenRepository.get emits read failure and prompts for token.
            harness.tokens.failNextGet = IOException("read error")
            harness.vm.connect(discovered)
            runCurrent()
            assertEquals(discovered, harness.vm.uiState.value.tokenRequest)
            assertNull(harness.vm.uiState.value.activeDevice)
            assertTrue(messages.any { it == "Could not read saved API token." })

            // submitToken() failing tokenRepository.put emits save failure but still opens the session.
            harness.tokens.failNextPut = IOException("encrypt error")
            harness.vm.submitToken(discovered, "fresh-valid-token")
            runCurrent()
            assertNull(harness.vm.uiState.value.tokenRequest)
            assertEquals(discovered, harness.vm.uiState.value.activeDevice)
            assertEquals(Link.Online, harness.vm.uiState.value.sessionState?.link)
            assertTrue(messages.any { it == "Could not save API token on this device." })

            collector.cancel()
        }
    }

    @Test
    fun savedCamerasFlowIoExceptionEmitsMessageWithoutWipingHydratedDevices() {
        val failGate = CompletableDeferred<Unit>()
        val failingSaved = object : SavedCameraRepository {
            override val addresses: Flow<List<Pair<String, Int>>> = flow {
                emit(listOf("192.168.1.10" to 80))
                failGate.await()
                throw IOException("storage offline")
            }

            override suspend fun add(host: String, port: Int) = Unit
            override suspend fun remove(host: String, port: Int) = Unit
        }
        runVmTest(savedCamerasOverride = failingSaved) { harness ->
            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()
            assertEquals(listOf("ip:192.168.1.10:80"), harness.vm.uiState.value.devices.map { it.key })

            failGate.complete(Unit)
            runCurrent()
            assertEquals(listOf("Could not load saved cameras."), messages)
            assertEquals(
                listOf("ip:192.168.1.10:80"),
                harness.vm.uiState.value.devices.map { it.key },
                "IOException on savedCameras.addresses must not wipe already hydrated devices",
            )
            collector.cancel()
        }
    }

    @Test
    fun switchingDirectlyFromArmedDeviceAToDeviceBSendsStopOnAAndDetachesObservers() {
        val deviceA = FoundDevice("aaaaaaaaaaaa", "cam-a", "192.168.1.10", 80, "1.3.0", 10L)
        val deviceB = FoundDevice("bbbbbbbbbbbb", "cam-b", "192.168.1.20", 80, "1.3.0", 10L)
        val stopGateA = CompletableDeferred<Reply>()
        var stopStartedA = false
        val transportA = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    stopStartedA = true
                    stopGateA.await()
                } else {
                    null
                }
            }
        }
        val transportB = ScriptedTransport()
        runVmTest(
            initialTokens = mapOf(deviceA.key to "token-a", deviceB.key to "token-b"),
            transportFactory = { device, _ -> if (device.key == deviceA.key) transportA else transportB },
        ) { harness ->
            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()

            harness.vm.connect(deviceA)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.uiState.value.sessionState?.owned == true)

            harness.vm.connect(deviceB)
            runCurrent()
            assertTrue(stopStartedA, "switching away from armed device A must issue emergency STOP on A")
            assertEquals(deviceB, harness.vm.uiState.value.activeDevice)
            assertEquals(Link.Online, harness.vm.uiState.value.sessionState?.link)
            assertFalse(harness.vm.uiState.value.sessionState?.owned == true)

            // Late failure on detached session A must not leak notices or overwrite device B's state.
            stopGateA.complete(Reply.Timeout)
            runCurrent()
            assertEquals(deviceB, harness.vm.uiState.value.activeDevice)
            assertEquals(Link.Online, harness.vm.uiState.value.sessionState?.link)
            assertTrue(messages.isEmpty(), "detached session A notices must not forward to effects")
            collector.cancel()
        }
    }

    @Test
    fun sessionNoticesForwardToViewModelEffects() {
        val transport = ScriptedTransport().apply {
            referenced = false
            onCommand = { body ->
                if (body.contains("\"arm\"")) {
                    Reply.State(409, snapshot().copy(result = FirmwareCode.NotReferenced.wireValue))
                } else {
                    null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()

            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            assertEquals(listOf(friendlyResult(FirmwareCode.NotReferenced)), messages)
            collector.cancel()
        }
    }

    @Test
    fun stopCancelsActiveNudgeWithoutSendingTrailingZeroJog() {
        val jogBodies = mutableListOf<String>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"jog\"")) jogBodies += body
                null
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            harness.vm.nudge(JogVector(0.5, 0.0))
            advanceTimeBy(200)
            assertTrue(harness.vm.uiState.value.sessionState?.jogActive == true)
            assertTrue(jogBodies.isNotEmpty())

            harness.vm.stop()
            runCurrent()
            assertTrue(transport.stopped)
            val jogsAtStop = jogBodies.size

            // Past the 700 ms NUDGE_MS deadline, the cancelled nudge must not send JogVector.Zero.
            advanceTimeBy(800)
            assertEquals(jogsAtStop, jogBodies.size)
        }
    }

    @Test
    fun remoteRouteStateDeduplicatesSeqOnlyHeartbeats() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.key to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            val routeEmissions = mutableListOf<RemoteRouteState?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.vm.remoteRouteState.collect { routeEmissions += it }
            }

            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.uiState.value.sessionState?.owned == true)

            val emissionsAfterArm = routeEmissions.size
            val seqAfterArm = transport.seq
            advanceTimeBy(3_500)
            assertTrue(
                transport.seq >= seqAfterArm + 3,
                "expected at least 3 heartbeats to advance seq (was $seqAfterArm, now ${transport.seq})",
            )
            assertEquals(
                emissionsAfterArm,
                routeEmissions.size,
                "seq-only heartbeats must not trigger remoteRouteState emissions",
            )

            // An observable state transition emits a new RemoteRouteState.
            harness.vm.stop()
            runCurrent()
            assertTrue(routeEmissions.size > emissionsAfterArm)
            assertFalse(assertNotNull(routeEmissions.last()).uiModel.canJog)
        }
    }

    private data class VmHarness(
        val vm: CamxViewModel,
        val tokens: FakeTokenRepository,
        val saved: FakeSavedCameraRepository,
        val lifecycle: FakeLifecycle,
        val store: ViewModelStore,
        val closeCountProvider: () -> Int,
    ) {
        fun closeCount(): Int = closeCountProvider()
    }
}

private class FakeTokenRepository(
    val tokens: MutableMap<String, String> = mutableMapOf(),
) : TokenRepository {
    val deferredGet = mutableMapOf<String, CompletableDeferred<String?>>()
    var failNextGet: IOException? = null
    var failNextPut: IOException? = null
    var failNextRemove: IOException? = null

    override suspend fun get(deviceKey: String): String? {
        failNextGet?.let {
            failNextGet = null
            throw it
        }
        deferredGet.remove(deviceKey)?.let { return it.await() }
        return tokens[deviceKey]
    }

    override suspend fun put(deviceKey: String, token: String) {
        failNextPut?.let {
            failNextPut = null
            throw it
        }
        tokens[deviceKey] = token
    }

    override suspend fun remove(deviceKey: String) {
        failNextRemove?.let {
            failNextRemove = null
            throw it
        }
        tokens.remove(deviceKey)
    }
}

private class FakeSavedCameraRepository(
    initial: List<Pair<String, Int>> = emptyList(),
) : SavedCameraRepository {
    override val addresses = MutableStateFlow(initial)
    var failNextAdd: IOException? = null
    var failNextRemove: IOException? = null

    override suspend fun add(host: String, port: Int) {
        failNextAdd?.let {
            failNextAdd = null
            throw it
        }
        val pair = host to port
        if (pair !in addresses.value) {
            addresses.value = addresses.value + pair
        }
    }

    override suspend fun remove(host: String, port: Int) {
        failNextRemove?.let {
            failNextRemove = null
            throw it
        }
        addresses.value = addresses.value.filterNot { it == (host to port) }
    }
}

private class FakeLifecycle(initialState: State) : Lifecycle() {
    private val observers = mutableListOf<DefaultLifecycleObserver>()
    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = this@FakeLifecycle
    }

    var state: State = initialState
        private set

    val observerCount: Int get() = observers.size

    override val currentState: State get() = state

    override fun addObserver(observer: LifecycleObserver) {
        if (observer is DefaultLifecycleObserver) {
            observers += observer
        }
    }

    override fun removeObserver(observer: LifecycleObserver) {
        observers.remove(observer)
    }

    fun moveToStop() {
        state = State.CREATED
        for (observer in observers.toList()) observer.onStop(owner)
    }

    fun moveToStart() {
        state = State.STARTED
        for (observer in observers.toList()) observer.onStart(owner)
    }
}

private class ScriptedTransport : CamxTransport {
    var epoch = 100L
    var seq = 0L
    var armed = false
    var referenced = true
    var stopped = false
    var moving = false
    var jogging = false
    var onCommand: (suspend (String) -> Reply?)? = null

    override suspend fun readState(): Reply = Reply.State(200, snapshot())

    override suspend fun command(body: String): Reply {
        onCommand?.invoke(body)?.let { return it }
        return when {
            body.contains("\"stop\"") -> {
                stopped = true
                jogging = false
                moving = false
                epoch++
                seq = 0
                Reply.State(200, snapshot())
            }
            body.contains("\"arm\"") -> {
                seq++
                armed = true
                Reply.State(200, snapshot())
            }
            body.contains("\"disarm\"") -> {
                armed = false
                referenced = false
                jogging = false
                moving = false
                epoch++
                seq = 0
                Reply.State(200, snapshot())
            }
            body.contains("\"jog\"") -> {
                seq++
                val isZero = body.contains("\"pan\":0.0,\"tilt\":0.0")
                jogging = !isZero
                moving = true
                Reply.State(200, snapshot())
            }
            else -> {
                seq++
                Reply.State(200, snapshot())
            }
        }
    }

    fun snapshot(stopped: Boolean = this.stopped) = DeviceState(
        apiMinor = 1,
        epoch = epoch,
        seq = seq,
        armed = armed,
        referenced = referenced,
        stopped = stopped,
        moving = moving,
        jogging = jogging,
        axes = listOf(
            Axis(0.0, minimum = -170.0, maximum = 170.0),
            Axis(0.0, minimum = -30.0, maximum = 50.0),
        ),
    )
}
