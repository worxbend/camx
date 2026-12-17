package dev.camx.remote.app

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import dev.camx.remote.app.ui.DiscoverAction
import dev.camx.remote.app.ui.DiscoverUiState
import dev.camx.remote.app.ui.RemoteAction
import dev.camx.remote.app.ui.RemoteRouteState
import dev.camx.remote.app.ui.SIGNAL_FADING_MS
import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.MAX_COMMAND_BYTES
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.client.Reply
import dev.camx.remote.discovery.BEACON_EXPIRY_MS
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.MAX_DISCOVERED_DEVICES
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.JOG_MIN
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.MAX_SEQ
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.isValidPresetName
import dev.camx.remote.session.Link
import dev.camx.remote.session.MSG_UNAUTHORIZED
import dev.camx.remote.session.friendlyResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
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
import kotlin.math.abs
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
            harness.vm.discoverUiState.value.devices.map { it.key },
        )

        harness.saved.addresses.value = listOf("192.168.1.20" to 8080, "10.0.0.5" to 80)
        runCurrent()
        assertEquals(
            listOf("ip:192.168.1.20:8080", "ip:10.0.0.5:80"),
            harness.vm.discoverUiState.value.devices.map { it.key },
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
            assertEquals(listOf("cam-studio"), harness.vm.discoverUiState.value.devices.map { it.name })

            // After 5 s of silence the expiry loop drops the discovered camera.
            advanceTimeBy(6_000)
            assertTrue(harness.vm.discoverUiState.value.devices.isEmpty())

            harness.vm.stopDiscovery()
            runCurrent()
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()
            assertTrue(
                harness.vm.discoverUiState.value.devices.isEmpty(),
                "stopped discovery must not collect beacons",
            )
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
            assertNotNull(harness.vm.discoverUiState.value.discoveryError)

            harness.vm.startDiscovery()
            runCurrent()
            assertNotNull(harness.vm.discoverUiState.value.discoveryError)

            harness.vm.startDiscovery()
            runCurrent()
            assertNull(harness.vm.discoverUiState.value.discoveryError)

            liveBeacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-retry", "192.168.1.41"))
            runCurrent()
            assertEquals(listOf("cam-retry"), harness.vm.discoverUiState.value.devices.map { it.name })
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
        assertEquals("ip:192.168.1.50:8080", harness.vm.tokenRequest.value?.key)

        val manualItem = harness.vm.discoverUiState.value.devices.single()
        assertEquals("ip:192.168.1.50:8080", manualItem.key)
        val manualDevice = FoundDevice.manual("192.168.1.50", 8080)
        harness.tokens.tokens[manualDevice.tokenKey] = "saved-token"
        harness.vm.forget(manualDevice)
        runCurrent()

        assertTrue(harness.saved.addresses.value.isEmpty())
        assertTrue(harness.vm.discoverUiState.value.devices.isEmpty())
        assertNull(harness.vm.tokenRequest.value)
        assertNull(harness.tokens.tokens[manualDevice.tokenKey])

        // Non-manual devices are ignored by forget().
        val discovered = FoundDevice("a1b2c3d4e5f6", "cam", "192.168.1.2", 80, "1.3.0", lastSeenMs = 100L)
        harness.tokens.tokens[discovered.tokenKey] = "keep-me"
        harness.vm.forget(discovered)
        runCurrent()
        assertEquals("keep-me", harness.tokens.tokens[discovered.tokenKey])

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

        runVmTest(initialTokens = mapOf(deviceB.tokenKey to "token-b")) { harness ->
            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()

            // Rapid tap: connect(A) suspends on token lookup, connect(B) cancels connect(A).
            harness.tokens.deferredGet[deviceA.tokenKey] = gateA
            harness.vm.connect(deviceA)
            runCurrent()
            harness.vm.connect(deviceB)
            runCurrent()
            gateA.complete("token-a")
            runCurrent()
            assertEquals(deviceB, harness.vm.activeDevice.value)
            assertEquals(deviceB, harness.vm.remoteRouteState.value?.device)

            // Rejects invalid token without closing tokenRequest or saving it.
            harness.vm.requestToken(deviceA)
            assertEquals(deviceA, harness.vm.tokenRequest.value)
            harness.vm.submitToken(deviceA, "bad token\r\n")
            runCurrent()
            assertEquals(deviceA, harness.vm.tokenRequest.value)
            assertNull(harness.tokens.tokens[deviceA.tokenKey])
            assertTrue(messages.any { it.contains("printable ASCII") })

            // Valid token saves, clears dialog, and opens session for deviceA.
            harness.vm.submitToken(deviceA, "valid-token-a")
            runCurrent()
            assertNull(harness.vm.tokenRequest.value)
            assertEquals("valid-token-a", harness.tokens.tokens[deviceA.tokenKey])
            assertEquals(deviceA, harness.vm.activeDevice.value)
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)

            harness.vm.dismissToken()
            assertNull(harness.vm.tokenRequest.value)
            collector.cancel()
        }
    }

    @Test
    fun disconnectAndBackgroundCancelInFlightSendAndSendEmergencyStop() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)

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
            assertEquals("center", harness.vm.activeSession.value?.state?.pendingOp)

            harness.lifecycle.moveToStop()
            runCurrent()
            assertTrue(centerCancelled, "backgrounding must cancel in-flight send()")
            assertTrue(transport.stopped, "backgrounding while armed must send emergency STOP")

            // Return to foreground: session restarts and requires real firmware recovery (Disarm -> Reference -> Arm).
            transport.onCommand = null
            harness.lifecycle.moveToStart()
            runCurrent()
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)
            assertTrue(harness.vm.activeSession.value?.state?.device?.stopped == true)
            harness.vm.send(Command.Disarm)
            runCurrent()
            harness.vm.send(Command.Reference(0.0, 0.0))
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)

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
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.remoteRouteState.value)
            assertNull(harness.vm.activeSession.value)
        }
    }

    @Test
    fun overlappingNudgeAndActiveDragCancelOldNudgeWithoutZeroingActiveMotion() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            // First nudge starts; 300 ms later, user takes over with an active drag -> first nudge must NOT zero it at 700 ms.
            harness.vm.nudge(JogVector(0.5, 0.0))
            advanceTimeBy(300)
            assertTrue(harness.vm.activeSession.value?.state?.jogActive == true)
            harness.vm.jog(JogVector(0.7, 0.0))
            advanceTimeBy(600) // past the original 700 ms nudge deadline

            assertTrue(
                harness.vm.activeSession.value?.state?.jogActive == true,
                "cancelled nudge must not zero out an active user drag",
            )

            // Release drag, finish brake, then verify overlapping nudges extend cleanly without early zeroing.
            harness.vm.jog(JogVector.Zero)
            advanceTimeBy(100)
            transport.moving = false
            advanceTimeBy(200)
            assertFalse(harness.vm.activeSession.value?.state?.jogActive == true)

            harness.vm.nudge(JogVector(0.4, 0.0))
            advanceTimeBy(400)
            assertTrue(harness.vm.activeSession.value?.state?.jogActive == true)
            harness.vm.nudge(JogVector(0.4, 0.0)) // cancels first nudge before its 700 ms zero
            advanceTimeBy(400) // t=800 from first nudge, t=400 from second -> still active
            assertTrue(harness.vm.activeSession.value?.state?.jogActive == true)

            advanceTimeBy(400) // past second nudge's 700 ms -> zeroed
            assertFalse(harness.vm.activeSession.value?.state?.jogActive == true)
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
            createDispatcher = ::UnconfinedTestDispatcher,
        ) { harness ->
            harness.vm.connect(device)
            harness.vm.send(Command.Arm)
            assertEquals("arm", harness.vm.activeSession.value?.state?.pendingOp)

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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
            createDispatcher = ::UnconfinedTestDispatcher,
        ) { harness ->
            harness.vm.connect(device)
            harness.vm.send(Command.Arm)
            assertEquals("arm", harness.vm.activeSession.value?.state?.pendingOp)

            harness.vm.disconnect()

            assertTrue(armCancelled, "disconnect must cancel in-flight Arm")
            assertTrue(transport.stopped, "disconnect during in-flight Arm must still send emergency STOP")
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.remoteRouteState.value)
            assertNull(harness.vm.activeSession.value)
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
            createDispatcher = ::UnconfinedTestDispatcher,
        ) { harness ->
            harness.vm.connect(device)
            harness.vm.send(Command.Arm)
            assertEquals("arm", harness.vm.activeSession.value?.state?.pendingOp)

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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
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
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.remoteRouteState.value)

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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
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
            val tokens = FakeTokenRepository(mutableMapOf(device.tokenKey to "valid-token"))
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
                    vm.activeSession.first { it?.state?.link == Link.Online }
                }
                vm.send(Command.Arm)
                withTimeout(5_000L) {
                    vm.activeSession.first { it?.state?.owned == true }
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)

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
                manual.tokenKey to "saved-manual-token",
                discovered.tokenKey to "bad token with space",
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
            assertEquals("saved-manual-token", harness.tokens.tokens[manual.tokenKey])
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
            assertEquals(discovered, harness.vm.tokenRequest.value)
            assertNull(harness.vm.activeDevice.value)
            harness.vm.dismissToken()

            // connect() failing tokenRepository.get emits read failure and prompts for token.
            harness.tokens.failNextGet = IOException("read error")
            harness.vm.connect(discovered)
            runCurrent()
            assertEquals(discovered, harness.vm.tokenRequest.value)
            assertNull(harness.vm.activeDevice.value)
            assertTrue(messages.any { it == "Could not read saved API token." })

            // submitToken() failing tokenRepository.put emits save failure but still opens the session.
            harness.tokens.failNextPut = IOException("encrypt error")
            harness.vm.submitToken(discovered, "fresh-valid-token")
            runCurrent()
            assertNull(harness.vm.tokenRequest.value)
            assertEquals(discovered, harness.vm.activeDevice.value)
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)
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
            assertEquals(listOf("ip:192.168.1.10:80"), harness.vm.discoverUiState.value.devices.map { it.key })

            failGate.complete(Unit)
            runCurrent()
            assertEquals(listOf("Could not load saved cameras."), messages)
            assertEquals(
                listOf("ip:192.168.1.10:80"),
                harness.vm.discoverUiState.value.devices.map { it.key },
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
            initialTokens = mapOf(deviceA.tokenKey to "token-a", deviceB.tokenKey to "token-b"),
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
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)

            harness.vm.connect(deviceB)
            runCurrent()
            assertTrue(stopStartedA, "switching away from armed device A must issue emergency STOP on A")
            assertEquals(deviceB, harness.vm.activeDevice.value)
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)
            assertFalse(harness.vm.activeSession.value?.state?.owned == true)

            // Late failure on detached session A must not leak notices or overwrite device B's state.
            stopGateA.complete(Reply.Timeout)
            runCurrent()
            assertEquals(deviceB, harness.vm.activeDevice.value)
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            harness.vm.nudge(JogVector(0.5, 0.0))
            advanceTimeBy(200)
            assertTrue(harness.vm.activeSession.value?.state?.jogActive == true)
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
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
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)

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
            assertFalse(assertNotNull(routeEmissions.last()).uiModel.jogPad.canJog)
        }
    }

    @Test
    fun manualStopThenDisconnectAndClearReusesInFlightStopWithoutDuplicate() {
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
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            harness.vm.stop()
            runCurrent()
            assertEquals(1, stopRequests)

            harness.vm.disconnect()
            harness.store.clear()
            runCurrent()
            assertEquals(1, stopRequests, "disconnect/clear must not send a duplicate competing STOP")
            assertEquals(0, harness.closeCount(), "onClose must await in-flight manual STOP")

            stopGate.complete(Reply.State(200, transport.snapshot(stopped = true)))
            runCurrent()
            assertEquals(listOf("stop-started", "stop-finished", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun hangingStopIsCancelledBeforeOnCloseOnTimeout() {
        val events = mutableListOf<String>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                if (body.contains("\"stop\"")) {
                    suspendCancellableCoroutine<Reply> { continuation ->
                        continuation.invokeOnCancellation {
                            events += "stop-cancelled"
                        }
                    }
                } else {
                    null
                }
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
            onClose = { events += "onClose" },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()

            harness.store.clear()
            runCurrent()
            assertTrue(events.isEmpty())

            advanceTimeBy(REQUEST_TIMEOUT_MS)
            runCurrent()
            assertEquals(listOf("stop-cancelled", "onClose"), events)
            assertEquals(1, harness.closeCount())
        }
    }

    @Test
    fun savedCamerasRecoversAfterTransientIoExceptionOnStartDiscovery() {
        val failGate = CompletableDeferred<Unit>()
        var subscriptions = 0
        val recoveringSaved = object : SavedCameraRepository {
            override val addresses: Flow<List<Pair<String, Int>>> = flow {
                subscriptions++
                if (subscriptions == 1) {
                    emit(listOf("192.168.1.10" to 80))
                    failGate.await()
                    throw IOException("storage offline")
                } else {
                    emit(listOf("192.168.1.10" to 80, "192.168.1.20" to 8080))
                }
            }

            override suspend fun add(host: String, port: Int) = Unit
            override suspend fun remove(host: String, port: Int) = Unit
        }
        runVmTest(savedCamerasOverride = recoveringSaved) { harness ->
            assertEquals(listOf("ip:192.168.1.10:80"), harness.vm.discoverUiState.value.devices.map { it.key })

            failGate.complete(Unit)
            runCurrent()
            assertEquals(1, subscriptions)

            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(2, subscriptions)
            assertEquals(
                listOf("ip:192.168.1.10:80", "ip:192.168.1.20:8080"),
                harness.vm.discoverUiState.value.devices.map { it.key },
            )
        }
    }

    @Test
    fun forgetCancelsInFlightConnectAndDisconnectsActiveManualDevice() {
        val manualConnecting = FoundDevice.manual("192.168.1.50", 8080)
        val manualActive = FoundDevice.manual("192.168.1.60", 80)
        val tokenGate = CompletableDeferred<String?>()
        val transport = ScriptedTransport()
        runVmTest(
            initialSaved = listOf("192.168.1.50" to 8080, "192.168.1.60" to 80),
            initialTokens = mapOf(
                manualConnecting.tokenKey to "tok-connecting",
                manualActive.tokenKey to "tok-active",
            ),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            // In-flight connect for forgotten manual camera is cancelled before opening a session.
            harness.tokens.deferredGet[manualConnecting.tokenKey] = tokenGate
            harness.vm.connect(manualConnecting)
            runCurrent()
            harness.vm.forget(manualConnecting)
            runCurrent()
            tokenGate.complete("tok-connecting")
            runCurrent()
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.tokenRequest.value)
            assertNull(harness.tokens.tokens[manualConnecting.tokenKey])
            assertEquals(listOf("192.168.1.60" to 80), harness.saved.addresses.value)

            // Active armed manual camera stops, disconnects, and deletes persisted state on forget.
            harness.vm.connect(manualActive)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertEquals(manualActive, harness.vm.activeDevice.value)

            harness.vm.forget(manualActive)
            runCurrent()
            assertTrue(transport.stopped, "forgetting an armed active camera must send emergency STOP")
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.remoteRouteState.value)
            assertNull(harness.vm.activeSession.value)
            assertTrue(harness.saved.addresses.value.isEmpty())
            assertNull(harness.tokens.tokens[manualActive.tokenKey])
        }
    }

    @Test
    fun steadyStateBeaconsEmitZeroDiscoverUiStateUpdatesAndSilenceFlipsFadingOnce() {
        val beacons = MutableSharedFlow<Datagram>()
        runVmTest(beaconProvider = { beacons }) { harness ->
            val discoverEmissions = mutableListOf<DiscoverUiState>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.vm.discoverUiState.collect { discoverEmissions += it }
            }

            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery)
            runCurrent()

            val beacon = sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40")
            beacons.emit(beacon)
            runCurrent()
            assertEquals(1, harness.vm.discoverUiState.value.devices.size)
            assertFalse(harness.vm.discoverUiState.value.devices.single().isFading)

            val emissionsAfterInitialDiscovery = discoverEmissions.size

            // Steady-state 1 Hz beacons over 4 seconds must produce ZERO discoverUiState emissions.
            repeat(4) {
                advanceTimeBy(1_000)
                runCurrent()
                beacons.emit(beacon)
                runCurrent()
            }
            assertEquals(
                emissionsAfterInitialDiscovery,
                discoverEmissions.size,
                "steady-state 1 Hz beacons must not re-emit discoverUiState",
            )

            // Just before 2.5 s of silence, still Live with zero extra emissions.
            advanceTimeBy(SIGNAL_FADING_MS - 500L)
            runCurrent()
            assertEquals(emissionsAfterInitialDiscovery, discoverEmissions.size)
            assertFalse(harness.vm.discoverUiState.value.devices.single().isFading)

            // Crossing 2.5 s of silence flips isFading to true exactly once.
            advanceTimeBy(500L)
            runCurrent()
            assertEquals(emissionsAfterInitialDiscovery + 1, discoverEmissions.size)
            assertTrue(harness.vm.discoverUiState.value.devices.single().isFading)

            // Continued silence before 5 s expiry does not re-emit.
            advanceTimeBy(1_500L)
            runCurrent()
            assertEquals(emissionsAfterInitialDiscovery + 1, discoverEmissions.size)
            assertTrue(harness.vm.discoverUiState.value.devices.single().isFading)

            // Fresh beacon restores Live exactly once.
            beacons.emit(beacon)
            runCurrent()
            assertEquals(emissionsAfterInitialDiscovery + 2, discoverEmissions.size)
            assertFalse(harness.vm.discoverUiState.value.devices.single().isFading)

            harness.vm.onDiscoverAction(DiscoverAction.StopDiscovery)
            runCurrent()
        }
    }

    @Test
    fun localNetworkAccessGatesDiscoveryUntilGranted() {
        val beacons = MutableSharedFlow<Datagram>()
        runVmTest(beaconProvider = { beacons }) { harness ->
            harness.vm.onLocalNetworkAccessChanged(granted = false)
            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery)
            runCurrent()
            assertEquals(0, beacons.subscriptionCount.value, "no beacon socket without ACCESS_LOCAL_NETWORK")
            assertEquals(MSG_LOCAL_NETWORK_BLOCKED, harness.vm.discoverUiState.value.discoveryError)

            harness.vm.onLocalNetworkAccessChanged(granted = true)
            runCurrent()
            assertEquals(1, beacons.subscriptionCount.value, "grant resumes discovery for the visible Discover screen")
            assertNull(harness.vm.discoverUiState.value.discoveryError)
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()
            assertEquals(listOf("a1b2c3d4e5f6"), harness.vm.discoverUiState.value.devices.map { it.key })

            harness.vm.onDiscoverAction(DiscoverAction.StopDiscovery)
            runCurrent()
        }
    }

    @Test
    fun connectingWhileLocalNetworkIsBlockedExplainsWhyInsteadOfTimingOut() {
        val openedWith = mutableListOf<Pair<String, String>>()
        val manual = FoundDevice.manual("192.168.1.50", 80)
        runVmTest(
            initialTokens = mapOf(manual.tokenKey to "saved-token"),
            transportFactory = { device, token ->
                openedWith += device.host to token
                ScriptedTransport()
            },
        ) { harness ->
            val messages = mutableListOf<String>()
            backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            harness.vm.onLocalNetworkAccessChanged(granted = false)
            runCurrent()
            assertTrue(harness.vm.discoverUiState.value.localNetworkBlocked)

            harness.vm.onDiscoverAction(DiscoverAction.AddManual("192.168.1.50", 80))
            runCurrent()
            assertEquals(listOf(MSG_LOCAL_NETWORK_BLOCKED), messages)
            assertEquals(emptyList(), openedWith, "no session that could only time out as offline")
            assertNull(harness.vm.activeDevice.value)
            assertEquals(listOf("192.168.1.50" to 80), harness.saved.addresses.value, "the camera is still saved")

            // A token typed while blocked is kept for later, but no session starts.
            messages.clear()
            harness.vm.submitToken(FoundDevice.manual("192.168.1.51", 80), "typed-token")
            runCurrent()
            assertEquals(listOf(MSG_LOCAL_NETWORK_BLOCKED), messages)
            assertEquals(emptyList(), openedWith)
            assertEquals("typed-token", harness.tokens.tokens[FoundDevice.manual("192.168.1.51", 80).tokenKey])

            harness.vm.onLocalNetworkAccessChanged(granted = true)
            harness.vm.connect(manual)
            runCurrent()
            assertEquals(listOf("192.168.1.50" to "saved-token"), openedWith)
        }
    }

    @Test
    fun onDiscoverActionDispatchesConnectForgetAndAddManualSafely() {
        val beacons = MutableSharedFlow<Datagram>()
        val transport = ScriptedTransport()
        runVmTest(
            initialSaved = listOf("192.168.1.50" to 8080),
            initialTokens = mapOf("a1b2c3d4e5f6@192.168.1.40:80" to "tok-live"),
            beaconProvider = { beacons },
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery)
            runCurrent()
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()

            // Unknown keys and invalid manual addresses are ignored safely.
            harness.vm.onDiscoverAction(DiscoverAction.Connect("missing-key"))
            harness.vm.onDiscoverAction(DiscoverAction.Forget("missing-key"))
            harness.vm.onDiscoverAction(DiscoverAction.AddManual("not-an-ip", 80))
            runCurrent()
            assertNull(harness.vm.activeDevice.value)
            assertEquals(listOf("192.168.1.50" to 8080), harness.saved.addresses.value)

            // Connect by discovered device key opens the session.
            harness.vm.onDiscoverAction(DiscoverAction.Connect("a1b2c3d4e5f6"))
            runCurrent()
            assertEquals("a1b2c3d4e5f6", harness.vm.activeDevice.value?.key)

            // Forget by manual key removes the persisted manual entry.
            harness.vm.onDiscoverAction(DiscoverAction.Forget("ip:192.168.1.50:8080"))
            runCurrent()
            assertTrue(harness.saved.addresses.value.isEmpty())

            // AddManual persists and requests token for a new camera.
            harness.vm.onDiscoverAction(DiscoverAction.AddManual("192.168.1.60", 80))
            runCurrent()
            assertEquals(listOf("192.168.1.60" to 80), harness.saved.addresses.value)
            assertEquals("ip:192.168.1.60:80", harness.vm.tokenRequest.value?.key)
        }
    }

    @Test
    fun discoverUiStateDoesNotReEmitOnSessionTelemetryTicks() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            val discoverEmissions = mutableListOf<DiscoverUiState>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.vm.discoverUiState.collect { discoverEmissions += it }
            }

            harness.vm.connect(device)
            runCurrent()
            val emissionsBeforeTelemetry = discoverEmissions.size

            harness.vm.send(Command.Arm)
            runCurrent()
            advanceTimeBy(3_500)
            assertTrue(transport.seq >= 3)
            assertEquals(
                emissionsBeforeTelemetry,
                discoverEmissions.size,
                "session telemetry ticks must not re-emit discoverUiState",
            )
        }
    }

    @Test
    fun effectsDropOldestWhenBufferOverflows() {
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest { harness ->
            repeat(70) {
                harness.vm.submitToken(device, "bad token")
            }
            harness.saved.failNextAdd = IOException("disk full")
            harness.vm.addManual("10.0.0.8")
            runCurrent()

            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()
            assertTrue(
                messages.lastOrNull() == "Could not save camera on this device.",
                "newest effect must survive buffer overflow; saw last=${messages.lastOrNull()}",
            )
            collector.cancel()
        }
    }

    private fun recoveringSavedCameras(
        initial: List<Pair<String, Int>>,
        failGate: CompletableDeferred<Unit>,
        onSubscribe: () -> Unit,
    ): SavedCameraRepository {
        val backing = MutableStateFlow(initial)
        var firstSubscription = true
        return object : SavedCameraRepository {
            override val addresses: Flow<List<Pair<String, Int>>> = flow {
                onSubscribe()
                if (firstSubscription) {
                    firstSubscription = false
                    emit(backing.value)
                    failGate.await()
                    throw IOException("storage offline")
                } else {
                    backing.collect { emit(it) }
                }
            }

            override suspend fun add(host: String, port: Int) {
                val pair = host to port
                if (pair !in backing.value) backing.value = backing.value + pair
            }

            override suspend fun remove(host: String, port: Int) {
                backing.value = backing.value.filterNot { it == (host to port) }
            }
        }
    }

    @Test
    fun savedCamerasRecoversAfterTransientIoExceptionOnAddManual() {
        val failGate = CompletableDeferred<Unit>()
        var subscriptions = 0
        val recoveringSaved = recoveringSavedCameras(listOf("192.168.1.10" to 80), failGate) { subscriptions++ }
        runVmTest(savedCamerasOverride = recoveringSaved) { harness ->
            assertEquals(listOf("ip:192.168.1.10:80"), harness.vm.discoverUiState.value.devices.map { it.key })

            failGate.complete(Unit)
            runCurrent()
            assertEquals(1, subscriptions)

            assertTrue(harness.vm.addManual("192.168.1.30:8080"))
            runCurrent()
            assertEquals(2, subscriptions, "successful addManual() must re-subscribe savedCameras SSOT")
            assertEquals(
                listOf("ip:192.168.1.10:80", "ip:192.168.1.30:8080"),
                harness.vm.discoverUiState.value.devices.map { it.key },
            )
        }
    }

    @Test
    fun savedCamerasRecoversAfterTransientIoExceptionOnForget() {
        val failGate = CompletableDeferred<Unit>()
        var subscriptions = 0
        val recoveringSaved = recoveringSavedCameras(
            listOf("192.168.1.10" to 80, "192.168.1.20" to 8080),
            failGate,
        ) { subscriptions++ }
        runVmTest(savedCamerasOverride = recoveringSaved) { harness ->
            assertEquals(
                listOf("ip:192.168.1.10:80", "ip:192.168.1.20:8080"),
                harness.vm.discoverUiState.value.devices.map { it.key },
            )

            failGate.complete(Unit)
            runCurrent()
            assertEquals(1, subscriptions)

            harness.vm.forget(FoundDevice.manual("192.168.1.10", 80))
            runCurrent()
            assertEquals(2, subscriptions, "successful forget() must re-subscribe savedCameras SSOT")
            assertEquals(
                listOf("ip:192.168.1.20:8080"),
                harness.vm.discoverUiState.value.devices.map { it.key },
            )
        }
    }

    @Test
    fun forgetCancelsInFlightConnectWithoutOpeningTokenDialogAndPreservesUnrelatedConnect() {
        val manualA = FoundDevice.manual("192.168.1.50", 8080)
        val manualB = FoundDevice.manual("192.168.1.60", 80)
        val missingTokenGate = CompletableDeferred<String?>()
        val validTokenGate = CompletableDeferred<String?>()
        runVmTest(
            initialSaved = listOf("192.168.1.50" to 8080, "192.168.1.60" to 80),
            initialTokens = mapOf(manualB.tokenKey to "tok-b"),
        ) { harness ->
            // Forgetting manualA while its connect lookup is pending suppresses TokenDialog even when token is null.
            harness.tokens.deferredGet[manualA.tokenKey] = missingTokenGate
            harness.vm.connect(manualA)
            runCurrent()
            harness.vm.forget(manualA)
            runCurrent()
            missingTokenGate.complete(null)
            runCurrent()
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.remoteRouteState.value)
            assertNull(harness.vm.tokenRequest.value)

            // Forgetting an unrelated device must not cancel manualB's in-flight connect.
            harness.tokens.deferredGet[manualB.tokenKey] = validTokenGate
            harness.vm.connect(manualB)
            runCurrent()
            harness.vm.forget(FoundDevice.manual("192.168.1.70", 80))
            runCurrent()
            validTokenGate.complete("tok-b")
            runCurrent()
            assertEquals(manualB, harness.vm.activeDevice.value)
            assertEquals(manualB, harness.vm.remoteRouteState.value?.device)
        }
    }

    @Test
    fun forgetIsSerializedBeforeSubsequentSubmitTokenSoTrailingRemovePreservesNewToken() {
        val manual = FoundDevice.manual("192.168.1.50", 8080)
        val removeGate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        runVmTest(
            initialSaved = listOf("192.168.1.50" to 8080),
            initialTokens = mapOf(manual.tokenKey to "old-token"),
        ) { harness ->
            harness.saved.deferredRemove["192.168.1.50" to 8080] = removeGate
            harness.saved.onRemove = { events += "saved-remove" }
            harness.tokens.onRemove = { events += "token-remove" }
            harness.tokens.onPut = { events += "token-put" }

            // forget() enters storageMutex and suspends inside savedCameras.remove.
            harness.vm.forget(manual)
            runCurrent()
            assertTrue(events.isEmpty())

            // submitToken() arrives before forget()'s trailing tokenRepository.remove runs.
            harness.vm.submitToken(manual, "new-token")
            runCurrent()
            assertEquals("old-token", harness.tokens.tokens[manual.tokenKey], "submitToken must wait for storageMutex")

            removeGate.complete(Unit)
            runCurrent()
            assertEquals(listOf("saved-remove", "token-remove", "token-put"), events)
            assertEquals(
                "new-token",
                harness.tokens.tokens[manual.tokenKey],
                "forget's remove must not delete new token",
            )
            assertEquals(manual, harness.vm.activeDevice.value)
            assertEquals(manual, harness.vm.remoteRouteState.value?.device)
            assertNull(harness.vm.tokenRequest.value)
        }
    }

    @Test
    fun onProcessBackgroundCancelsActiveDiscoveryAndPendingConnectLookup() {
        val beacons = MutableSharedFlow<Datagram>()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-studio", "192.168.1.40", 80, "1.3.0", 0L)
        val tokenGate = CompletableDeferred<String?>()
        runVmTest(beaconProvider = { beacons }) { harness ->
            harness.vm.startDiscovery()
            runCurrent()
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()
            assertEquals(listOf("a1b2c3d4e5f6"), harness.vm.discoverUiState.value.devices.map { it.key })

            harness.tokens.deferredGet[device.tokenKey] = tokenGate
            harness.vm.connect(device)
            runCurrent()

            // Process moving to background must cancel both discovery and pending connect token lookup.
            harness.lifecycle.moveToStop()
            runCurrent()

            beacons.emit(sampleBeacon("bbbbbbbbbbbb", "cam-after-bg", "192.168.1.41"))
            tokenGate.complete("valid-token")
            runCurrent()

            assertEquals(
                listOf("a1b2c3d4e5f6"),
                harness.vm.discoverUiState.value.devices.map { it.key },
                "discovery must stop collecting beacons after process background",
            )
            assertNull(harness.vm.activeDevice.value, "pending connect must be cancelled on process background")
            assertNull(harness.vm.remoteRouteState.value)
            assertNull(harness.vm.tokenRequest.value)
        }
    }

    @Test
    fun startDiscoveryIsIdempotentWhileActiveAndExposesErrorOnDiscoverUiState() {
        var providerCalls = 0
        val liveBeacons = MutableSharedFlow<Datagram>()
        val provider: () -> Flow<Datagram> = {
            when (++providerCalls) {
                1 -> flow { throw IOException("socket bind failed") }
                else -> liveBeacons
            }
        }
        runVmTest(beaconProvider = provider) { harness ->
            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(1, providerCalls)
            assertNotNull(harness.vm.discoverUiState.value.discoveryError)

            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(2, providerCalls)
            assertNull(harness.vm.discoverUiState.value.discoveryError)

            // Repeated startDiscovery() while already active must be idempotent.
            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(2, providerCalls, "active discovery must not re-subscribe beacon flow")

            harness.vm.stopDiscovery()
            runCurrent()
            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(3, providerCalls, "startDiscovery() after stopDiscovery() must start a fresh collector")
        }
    }

    @Test
    fun slicedStateFlowsExposeActiveDeviceTokenRequestWithoutSpuriousActiveDeviceEmissions() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(transportFactory = { _, _ -> transport }) { harness ->
            val activeEmissions = mutableListOf<FoundDevice?>()
            val tokenEmissions = mutableListOf<FoundDevice?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.vm.activeDevice.collect { activeEmissions += it }
            }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.vm.tokenRequest.collect { tokenEmissions += it }
            }

            assertEquals(listOf<FoundDevice?>(null), activeEmissions)
            assertEquals(listOf<FoundDevice?>(null), tokenEmissions)

            harness.vm.connect(device)
            runCurrent()
            assertEquals(device, harness.vm.tokenRequest.value)
            assertNull(harness.vm.activeDevice.value)

            harness.vm.dismissToken()
            runCurrent()
            assertNull(harness.vm.tokenRequest.value)

            harness.vm.requestToken(device)
            runCurrent()
            assertEquals(device, harness.vm.tokenRequest.value)

            harness.vm.submitToken(device, "valid-token")
            runCurrent()
            assertNull(harness.vm.tokenRequest.value)
            assertEquals(device, harness.vm.activeDevice.value)
            assertEquals(listOf(null, device), activeEmissions)

            // Telemetry updates and heartbeats must not re-emit activeDevice.
            harness.vm.send(Command.Arm)
            runCurrent()
            advanceTimeBy(3_500)
            assertEquals(listOf(null, device), activeEmissions)

            harness.vm.disconnect()
            runCurrent()
            assertNull(harness.vm.activeDevice.value)
            assertEquals(listOf(null, device, null), activeEmissions)
        }
    }

    @Test
    fun onRemoteActionDispatchesSessionAndMotionCommands() {
        val sentBodies = mutableListOf<String>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                sentBodies += body
                null
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.onRemoteAction(RemoteAction.RequestToken)
            assertNull(harness.vm.tokenRequest.value)

            harness.vm.connect(device)
            runCurrent()

            harness.vm.onRemoteAction(RemoteAction.RequestToken)
            assertEquals(device, harness.vm.tokenRequest.value)
            harness.vm.dismissToken()

            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()

            harness.vm.onRemoteAction(RemoteAction.SetReference(10.0, -5.0))
            harness.vm.onRemoteAction(RemoteAction.Arm)
            harness.vm.onRemoteAction(RemoteAction.Center)
            harness.vm.onRemoteAction(RemoteAction.SetSpeed(0.5))
            runCurrent()
            val parsedInitial = sentBodies.map { assertNotNull(parseFlatJsonObject(it), "invalid JSON: $it") }
            val referenceCmd = assertNotNull(parsedInitial.firstOrNull { it.string("op") == "reference" })
            assertEquals(10.0, referenceCmd.double("pan"))
            assertEquals(-5.0, referenceCmd.double("tilt"))
            assertTrue(parsedInitial.any { it.string("op") == "arm" })
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)
            assertTrue(parsedInitial.any { it.string("op") == "center" })
            assertEquals(0.0, transport.panDegrees)
            assertEquals(0.0, transport.tiltDegrees)
            val motionCmd = assertNotNull(parsedInitial.firstOrNull { it.string("op") == "motion" })
            assertEquals(0.5, motionCmd.double("speed"))
            assertEquals(0.5, harness.vm.activeSession.value?.state?.device?.motion?.speed)

            harness.vm.onRemoteAction(RemoteAction.Jog(JogVector(0.5, 0.0)))
            advanceTimeBy(200)
            assertTrue(harness.vm.activeSession.value?.state?.jogActive == true)
            val activeJogCmd = assertNotNull(
                sentBodies.mapNotNull(::parseFlatJsonObject)
                    .lastOrNull { it.string("op") == "jog" },
            )
            assertEquals(0.5, activeJogCmd.double("pan"))
            assertEquals(0.0, activeJogCmd.double("tilt"))

            harness.vm.onRemoteAction(RemoteAction.Jog(JogVector.Zero))
            advanceTimeBy(100)
            transport.moving = false
            advanceTimeBy(200)
            assertFalse(harness.vm.activeSession.value?.state?.jogActive == true)

            harness.vm.onRemoteAction(RemoteAction.Nudge(JogVector(-0.5, 0.0)))
            advanceTimeBy(400)
            assertTrue(harness.vm.activeSession.value?.state?.jogActive == true)
            val nudgeJogCmd = assertNotNull(
                sentBodies.mapNotNull(::parseFlatJsonObject)
                    .lastOrNull { it.string("op") == "jog" },
            )
            assertEquals(-0.5, nudgeJogCmd.double("pan"))
            assertEquals(0.0, nudgeJogCmd.double("tilt"))

            harness.vm.onRemoteAction(RemoteAction.Stop)
            runCurrent()
            assertTrue(transport.stopped)

            harness.vm.onRemoteAction(RemoteAction.Disarm)
            runCurrent()
            assertFalse(transport.armed)

            harness.vm.onRemoteAction(RemoteAction.Disconnect)
            runCurrent()
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.remoteRouteState.value)
            assertTrue(messages.isEmpty(), "valid remote actions must not trigger error notices: $messages")
            collector.cancel()
        }
    }

    @Test
    fun onRemoteActionDispatchesValidPresetsAndRejectsOutOfBoundsInputs() {
        val sentBodies = mutableListOf<String>()
        val transport = ScriptedTransport().apply {
            onCommand = { body ->
                sentBodies += body
                null
            }
        }
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.onRemoteAction(RemoteAction.Arm)
            runCurrent()
            sentBodies.clear()

            // Invalid coordinates, speed bounds, and preset slots/names must not dispatch.
            harness.vm.onRemoteAction(RemoteAction.SetReference(Double.NaN, 0.0))
            harness.vm.onRemoteAction(RemoteAction.SetReference(0.0, Double.POSITIVE_INFINITY))
            harness.vm.onRemoteAction(RemoteAction.SetSpeed(Double.NaN))
            harness.vm.onRemoteAction(RemoteAction.SetSpeed(SPEED_SCALE_MIN - 0.01))
            harness.vm.onRemoteAction(RemoteAction.SetSpeed(SPEED_SCALE_MAX + 0.01))
            harness.vm.onRemoteAction(RemoteAction.RecallPreset(-1))
            harness.vm.onRemoteAction(RemoteAction.RecallPreset(PRESET_SLOTS))
            harness.vm.onRemoteAction(RemoteAction.SavePreset(-1, "Wide"))
            harness.vm.onRemoteAction(RemoteAction.SavePreset(PRESET_SLOTS, "Wide"))
            harness.vm.onRemoteAction(RemoteAction.SavePreset(0, "bad\nname"))
            harness.vm.onRemoteAction(RemoteAction.ClearPreset(-1))
            harness.vm.onRemoteAction(RemoteAction.ClearPreset(PRESET_SLOTS))
            runCurrent()
            assertTrue(sentBodies.isEmpty(), "invalid inputs must not send commands")

            val messages = mutableListOf<String>()
            val collector = backgroundScope.launch {
                harness.vm.effects.collect { effect ->
                    if (effect is CamxUiEffect.ShowMessage) messages += effect.text
                }
            }
            runCurrent()

            harness.vm.onRemoteAction(RemoteAction.SavePreset(1, "Wide"))
            harness.vm.onRemoteAction(RemoteAction.RecallPreset(1))
            harness.vm.onRemoteAction(RemoteAction.ClearPreset(1))
            runCurrent()

            val parsedPresets = sentBodies.map { assertNotNull(parseFlatJsonObject(it), "invalid JSON: $it") }
            val saveCmd = assertNotNull(parsedPresets.firstOrNull { it.string("op") == "preset_save" })
            assertEquals(1L, saveCmd.long("slot"))
            assertEquals("Wide", saveCmd.string("name"))
            val moveCmd = assertNotNull(parsedPresets.firstOrNull { it.string("op") == "preset_move" })
            assertEquals(1L, moveCmd.long("slot"))
            val clearCmd = assertNotNull(parsedPresets.firstOrNull { it.string("op") == "preset_clear" })
            assertEquals(1L, clearCmd.long("slot"))
            assertFalse(transport.presets[1].valid)
            assertTrue(messages.isEmpty(), "valid preset sequence must not produce firmware errors: $messages")
            collector.cancel()
        }
    }

    @Test
    fun discoverySocketErrorStillFadesAndExpiresPreviouslyDiscoveredCameras() {
        val errorGate = CompletableDeferred<Unit>()
        val failingStream: () -> Flow<Datagram> = {
            flow {
                emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
                errorGate.await()
                throw IOException("network interface lost")
            }
        }
        runVmTest(
            initialSaved = listOf("192.168.1.10" to 80),
            beaconProvider = failingStream,
        ) { harness ->
            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(
                listOf("a1b2c3d4e5f6", "ip:192.168.1.10:80"),
                harness.vm.discoverUiState.value.devices.map { it.key },
            )
            assertFalse(harness.vm.discoverUiState.value.devices.first().isFading)

            // Socket fails 1 s after initial beacon: error banner appears, camera stays Live briefly.
            advanceTimeBy(1_000L)
            errorGate.complete(Unit)
            runCurrent()
            assertNotNull(harness.vm.discoverUiState.value.discoveryError)
            assertFalse(harness.vm.discoverUiState.value.devices.first { it.key == "a1b2c3d4e5f6" }.isFading)

            // Crossing SIGNAL_FADING_MS flips the previously discovered camera to fading despite socket failure.
            advanceTimeBy(SIGNAL_FADING_MS - 1_000L)
            runCurrent()
            assertTrue(harness.vm.discoverUiState.value.devices.first { it.key == "a1b2c3d4e5f6" }.isFading)

            // Crossing BEACON_EXPIRY_MS expires the discovered camera while retaining manual cameras.
            advanceTimeBy(BEACON_EXPIRY_MS - SIGNAL_FADING_MS + 1_000L)
            runCurrent()
            assertEquals(
                listOf("ip:192.168.1.10:80"),
                harness.vm.discoverUiState.value.devices.map { it.key },
            )
            assertNotNull(harness.vm.discoverUiState.value.discoveryError)
        }
    }

    @Test
    fun discoveryBuffersBurstUpToMaxDiscoveredDevicesWithoutDropping() {
        val burstProvider: () -> Flow<Datagram> = {
            flow {
                for (index in 0 until MAX_DISCOVERED_DEVICES) {
                    val id = index.toString(16).padStart(12, '0')
                    emit(sampleBeacon(id, "cam-$index", "192.168.1.${10 + index}"))
                }
            }
        }
        runVmTest(beaconProvider = burstProvider) { harness ->
            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(
                MAX_DISCOVERED_DEVICES,
                harness.vm.discoverUiState.value.devices.size,
                "beacon buffer must retain a full $MAX_DISCOVERED_DEVICES-camera burst without dropping",
            )
        }
    }

    @Test
    fun sendCommandStopThroughViewModelDispatchesEmergencyStop() {
        val transport = ScriptedTransport()
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(device.tokenKey to "valid-token"),
            transportFactory = { _, _ -> transport },
        ) { harness ->
            harness.vm.connect(device)
            runCurrent()
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)

            harness.vm.send(Command.Stop)
            runCurrent()
            assertTrue(transport.stopped, "send(Command.Stop) must dispatch emergency STOP instead of throwing")
        }
    }

    @Test
    fun spoofedBeaconForSavedCameraIdGetsTokenPromptInsteadOfSavedToken() {
        val beacons = MutableSharedFlow<Datagram>()
        val openedWith = mutableListOf<Pair<String, String>>()
        val trusted = FoundDevice("a1b2c3d4e5f6", "cam-studio", "192.168.1.40", 80, "camx-mini-1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(trusted.tokenKey to "saved-token"),
            beaconProvider = { beacons },
            transportFactory = { device, token ->
                openedWith += device.host to token
                ScriptedTransport()
            },
        ) { harness ->
            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery)
            runCurrent()
            // Anyone on the Wi-Fi can advertise the saved camera's id from their own address.
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.66"))
            runCurrent()

            harness.vm.onDiscoverAction(DiscoverAction.Connect("a1b2c3d4e5f6"))
            runCurrent()

            assertEquals(emptyList(), openedWith, "the saved token must not be sent to an unconfirmed address")
            assertEquals("192.168.1.66", harness.vm.tokenRequest.value?.host)
            assertNull(harness.vm.activeDevice.value)
        }
    }

    @Test
    fun reEnteringATokenAtANewAddressRevokesTheCamerasOldAddress() {
        val beacons = MutableSharedFlow<Datagram>()
        val openedWith = mutableListOf<Pair<String, String>>()
        val oldLease = FoundDevice("a1b2c3d4e5f6", "cam-studio", "192.168.1.40", 80, "camx-mini-1.3.0", 0L)
        val otherCamera = FoundDevice("0123456789ab", "cam-desk", "192.168.1.50", 80, "camx-mini-1.3.0", 0L)
        val manual = FoundDevice.manual("192.168.1.60", 8080)
        runVmTest(
            initialTokens = mapOf(
                oldLease.tokenKey to "token-at-old-lease",
                "a1b2c3d4e5f6" to "legacy-token",
                otherCamera.tokenKey to "other-token",
                manual.tokenKey to "manual-token",
            ),
            beaconProvider = { beacons },
            transportFactory = { device, token ->
                openedWith += device.host to token
                ScriptedTransport()
            },
        ) { harness ->
            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery)
            runCurrent()
            // The camera's DHCP lease changed: the user confirms the new address by entering the token there.
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.41"))
            runCurrent()
            harness.vm.onDiscoverAction(DiscoverAction.Connect("a1b2c3d4e5f6"))
            runCurrent()
            harness.vm.submitToken(assertNotNull(harness.vm.tokenRequest.value), "token-at-new-lease")
            runCurrent()
            assertEquals(
                mapOf(
                    "a1b2c3d4e5f6@192.168.1.41:80" to "token-at-new-lease",
                    otherCamera.tokenKey to "other-token",
                    manual.tokenKey to "manual-token",
                ),
                harness.tokens.tokens.toMap(),
                "only the newly confirmed address stays trusted for this camera",
            )
            harness.vm.disconnect()
            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery) // back on the Discover screen
            runCurrent()
            openedWith.clear()

            // Whoever takes over the old lease and claims the id gets a prompt, not the token.
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()
            harness.vm.onDiscoverAction(DiscoverAction.Connect("a1b2c3d4e5f6"))
            runCurrent()
            assertEquals(emptyList(), openedWith)
            assertEquals("192.168.1.40", harness.vm.tokenRequest.value?.host)
        }
    }

    @Test
    fun savedTokenIsReusedForTheAddressItWasEnteredFor() {
        val beacons = MutableSharedFlow<Datagram>()
        val openedWith = mutableListOf<Pair<String, String>>()
        val trusted = FoundDevice("a1b2c3d4e5f6", "cam-studio", "192.168.1.40", 80, "camx-mini-1.3.0", 0L)
        runVmTest(
            initialTokens = mapOf(trusted.tokenKey to "saved-token", "a1b2c3d4e5f6" to "legacy-token"),
            beaconProvider = { beacons },
            transportFactory = { device, token ->
                openedWith += device.host to token
                ScriptedTransport()
            },
        ) { harness ->
            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery)
            runCurrent()
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()

            harness.vm.onDiscoverAction(DiscoverAction.Connect("a1b2c3d4e5f6"))
            runCurrent()

            assertEquals(listOf("192.168.1.40" to "saved-token"), openedWith)
            assertNull(harness.vm.tokenRequest.value)
        }
    }

    @Test
    fun legacyIdOnlyTokenIsNeverSentAndIsDroppedWhenTheTokenIsReEntered() {
        val beacons = MutableSharedFlow<Datagram>()
        val openedWith = mutableListOf<Pair<String, String>>()
        runVmTest(
            initialTokens = mapOf("a1b2c3d4e5f6" to "legacy-token"),
            beaconProvider = { beacons },
            transportFactory = { device, token ->
                openedWith += device.host to token
                ScriptedTransport()
            },
        ) { harness ->
            harness.vm.onDiscoverAction(DiscoverAction.StartDiscovery)
            runCurrent()
            beacons.emit(sampleBeacon("a1b2c3d4e5f6", "cam-studio", "192.168.1.40"))
            runCurrent()

            harness.vm.onDiscoverAction(DiscoverAction.Connect("a1b2c3d4e5f6"))
            runCurrent()
            val prompted = assertNotNull(harness.vm.tokenRequest.value, "id-only tokens are not trusted any more")
            assertEquals(emptyList(), openedWith)

            harness.vm.submitToken(prompted, "fresh-token")
            runCurrent()

            assertEquals(listOf("192.168.1.40" to "fresh-token"), openedWith)
            assertEquals(mapOf("a1b2c3d4e5f6@192.168.1.40:80" to "fresh-token"), harness.tokens.tokens.toMap())
        }
    }

    @Test
    fun connectAndSubmitTokenStopActiveDiscoveryCollector() {
        val beacons = MutableSharedFlow<Datagram>()
        var activeCollectors = 0
        val deviceA = FoundDevice("aaaaaaaaaaaa", "cam-a", "192.168.1.10", 80, "1.3.0", 0L)
        val deviceB = FoundDevice("bbbbbbbbbbbb", "cam-b", "192.168.1.20", 80, "1.3.0", 0L)

        runVmTest(
            initialTokens = mapOf(deviceA.tokenKey to "token-a"),
            beaconProvider = {
                flow {
                    activeCollectors++
                    try {
                        beacons.collect { emit(it) }
                    } finally {
                        activeCollectors--
                    }
                }
            },
        ) { harness ->
            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(1, activeCollectors)

            beacons.emit(sampleBeacon(deviceA.key, deviceA.name, deviceA.host))
            runCurrent()
            assertEquals(listOf(deviceA.key), harness.vm.discoverUiState.value.devices.map { it.key })

            // Opening a session via connect() must stop the active discovery collector.
            harness.vm.connect(deviceA)
            runCurrent()
            assertEquals(deviceA, harness.vm.activeDevice.value)
            assertEquals(0, activeCollectors, "connect() opening a session must stop active discovery")

            beacons.emit(sampleBeacon("cccccccccccc", "cam-ignored-1", "192.168.1.30"))
            runCurrent()
            assertEquals(listOf(deviceA.key), harness.vm.discoverUiState.value.devices.map { it.key })

            // Restart discovery after disconnecting, then open via submitToken().
            harness.vm.disconnect()
            harness.vm.startDiscovery()
            runCurrent()
            assertEquals(1, activeCollectors)

            harness.vm.submitToken(deviceB, "token-b")
            runCurrent()
            assertEquals(deviceB, harness.vm.activeDevice.value)
            assertEquals(0, activeCollectors, "submitToken() opening a session must stop active discovery")

            beacons.emit(sampleBeacon("dddddddddddd", "cam-ignored-2", "192.168.1.40"))
            runCurrent()
            assertEquals(listOf(deviceA.key), harness.vm.discoverUiState.value.devices.map { it.key })
        }
    }

    @Test
    fun forgetDuringSuspendedSubmitTokenPreventsSessionOpenAndRemovesCameraAndToken() {
        val manual = FoundDevice.manual("192.168.1.50", 8080)
        val putGate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        runVmTest(initialSaved = listOf("192.168.1.50" to 8080)) { harness ->
            harness.tokens.deferredPut[manual.tokenKey] = putGate
            harness.tokens.onPut = { events += "token-put" }
            harness.saved.onRemove = { events += "saved-remove" }
            harness.tokens.onRemove = { events += "token-remove" }

            // submitToken() acquires storageMutex and suspends inside tokenRepository.put.
            harness.vm.submitToken(manual, "fresh-manual-token")
            runCurrent()
            assertTrue(events.isEmpty())

            // forget() arrives while put() is in flight: cancels connect and queues behind storageMutex.
            harness.vm.forget(manual)
            runCurrent()
            assertEquals(
                listOf("192.168.1.50" to 8080),
                harness.saved.addresses.value,
                "forget() must wait for storageMutex while submitToken's put() finishes",
            )

            // Once put() completes and releases storageMutex, ensureActive() prevents session open
            // and forget() removes both the saved camera and the newly written token.
            putGate.complete(Unit)
            runCurrent()

            assertEquals(listOf("token-put", "saved-remove", "token-remove"), events)
            assertNull(harness.vm.activeDevice.value, "cancelled submitToken must not open a session")
            assertNull(harness.vm.activeSession.value)
            assertNull(harness.vm.remoteRouteState.value)
            assertNull(harness.vm.tokenRequest.value)
            assertTrue(harness.saved.addresses.value.isEmpty(), "saved camera must be removed")
            assertNull(harness.tokens.tokens[manual.tokenKey], "newly written token must be removed by forget()")
        }
    }

    @Test
    fun unauthorizedTokenRecoveryReplacesSessionAndStopsArmedCameraOnTokenRotation() {
        val device = FoundDevice("a1b2c3d4e5f6", "cam-1", "192.168.1.40", 80, "1.3.0", 0L)
        val unauthorizedTransport = object : CamxTransport {
            override suspend fun readState(): Reply = Reply.Unauthorized
            override suspend fun command(body: String): Reply = Reply.Unauthorized
        }
        val freshTransport = ScriptedTransport()
        val rotatedTransport = ScriptedTransport()

        runVmTest(
            initialTokens = mapOf(device.tokenKey to "stale-token"),
            transportFactory = { _, token ->
                when (token) {
                    "fresh-token" -> freshTransport
                    "rotated-token" -> rotatedTransport
                    else -> unauthorizedTransport
                }
            },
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
            assertEquals(device, harness.vm.activeDevice.value)
            assertEquals(Link.Unauthorized, harness.vm.activeSession.value?.state?.link)
            assertTrue(harness.vm.remoteRouteState.value?.uiModel?.showUnauthorizedBanner == true)
            assertEquals(listOf(MSG_UNAUTHORIZED), messages)
            assertNull(harness.vm.tokenRequest.value)

            harness.vm.onRemoteAction(RemoteAction.RequestToken)
            assertEquals(device, harness.vm.tokenRequest.value)

            harness.vm.submitToken(device, "fresh-token")
            runCurrent()
            assertNull(harness.vm.tokenRequest.value)
            assertEquals("fresh-token", harness.tokens.tokens[device.tokenKey])
            assertEquals(device, harness.vm.activeDevice.value)
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)
            assertFalse(harness.vm.remoteRouteState.value?.uiModel?.showUnauthorizedBanner == true)

            // Replacing an armed same-device session via submitToken() must issue emergency STOP on the prior session.
            harness.vm.send(Command.Arm)
            runCurrent()
            assertTrue(harness.vm.activeSession.value?.state?.owned == true)

            harness.vm.onRemoteAction(RemoteAction.RequestToken)
            assertEquals(device, harness.vm.tokenRequest.value)
            harness.vm.submitToken(device, "rotated-token")
            runCurrent()

            assertTrue(
                freshTransport.stopped,
                "replacing an armed session via submitToken() must send emergency STOP to the prior session",
            )
            assertNull(harness.vm.tokenRequest.value)
            assertEquals("rotated-token", harness.tokens.tokens[device.tokenKey])
            assertEquals(device, harness.vm.activeDevice.value)
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)
            assertFalse(harness.vm.activeSession.value?.state?.owned == true)
            collector.cancel()
        }
    }

    @Test
    fun forgetSerializedBeforeSubsequentConnectOpensTokenDialogInsteadOfUsingDeletedToken() {
        val manual = FoundDevice.manual("192.168.1.50", 8080)
        val removeGate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        runVmTest(
            initialSaved = listOf("192.168.1.50" to 8080),
            initialTokens = mapOf(manual.tokenKey to "deleted-token"),
        ) { harness ->
            harness.saved.deferredRemove["192.168.1.50" to 8080] = removeGate
            harness.saved.onRemove = { events += "saved-remove" }
            harness.tokens.onRemove = { events += "token-remove" }
            harness.tokens.onGet = { events += "token-get" }

            // forget() acquires storageMutex and suspends inside savedCameras.remove.
            harness.vm.forget(manual)
            runCurrent()
            assertTrue(events.isEmpty())

            // connect() arrives before forget()'s trailing tokenRepository.remove executes.
            harness.vm.connect(manual)
            runCurrent()
            assertTrue(events.isEmpty(), "connect() must wait behind storageMutex until forget() finishes")
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.tokenRequest.value)

            removeGate.complete(Unit)
            runCurrent()
            assertEquals(listOf("saved-remove", "token-remove", "token-get"), events)
            assertTrue(harness.saved.addresses.value.isEmpty())
            assertNull(harness.tokens.tokens[manual.tokenKey])
            assertNull(harness.vm.activeDevice.value, "connect() must not open a session with a deleted token")
            assertNull(harness.vm.activeSession.value)
            assertNull(harness.vm.remoteRouteState.value)
            assertEquals(manual, harness.vm.tokenRequest.value)
        }
    }

    @Test
    fun addManualSerializedBeforeForgetRemovesCameraCleanlyAndExistingTokenConnectsDirectly() {
        val manualForgotten = FoundDevice.manual("192.168.1.50", 8080)
        val manualWithToken = FoundDevice.manual("192.168.1.60", 80)
        val addGate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        runVmTest(
            initialTokens = mapOf(
                manualForgotten.tokenKey to "stale-manual-token",
                manualWithToken.tokenKey to "existing-valid-token",
            ),
        ) { harness ->
            harness.saved.deferredAdd["192.168.1.50" to 8080] = addGate
            harness.saved.onAdd = { events += "saved-add" }
            harness.saved.onRemove = { events += "saved-remove" }
            harness.tokens.onRemove = { events += "token-remove" }

            // addManual() holds storageMutex inside savedCameras.add while forget() arrives.
            assertTrue(harness.vm.addManual("192.168.1.50:8080"))
            runCurrent()
            assertTrue(events.isEmpty())

            harness.vm.forget(manualForgotten)
            runCurrent()
            assertTrue(events.isEmpty(), "forget() must wait behind storageMutex while addManual() persists")

            addGate.complete(Unit)
            runCurrent()
            assertEquals(listOf("saved-add", "saved-remove", "token-remove"), events)
            assertTrue(harness.saved.addresses.value.isEmpty(), "forgotten camera must not reappear")
            assertTrue(harness.vm.discoverUiState.value.devices.isEmpty())
            assertNull(harness.tokens.tokens[manualForgotten.tokenKey])
            assertNull(harness.vm.activeDevice.value)
            assertNull(harness.vm.tokenRequest.value)

            // addManual() with an existing valid stored token connects directly without opening tokenRequest.
            val tokenRequestEmissions = mutableListOf<FoundDevice?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.vm.tokenRequest.collect { tokenRequestEmissions += it }
            }

            assertTrue(harness.vm.addManual("192.168.1.60"))
            runCurrent()
            assertEquals(listOf("192.168.1.60" to 80), harness.saved.addresses.value)
            assertEquals(listOf<FoundDevice?>(null), tokenRequestEmissions)
            assertEquals(manualWithToken, harness.vm.activeDevice.value)
            assertEquals(Link.Online, harness.vm.activeSession.value?.state?.link)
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
    val deferredPut = mutableMapOf<String, CompletableDeferred<Unit>>()
    var failNextGet: IOException? = null
    var failNextPut: IOException? = null
    var failNextRemove: IOException? = null
    var onGet: (() -> Unit)? = null
    var onPut: (() -> Unit)? = null
    var onRemove: (() -> Unit)? = null

    override suspend fun get(tokenKey: String): String? {
        failNextGet?.let {
            failNextGet = null
            throw it
        }
        deferredGet.remove(tokenKey)?.let { return it.await() }
        onGet?.invoke()
        return tokens[tokenKey]
    }

    override suspend fun put(tokenKey: String, token: String) {
        failNextPut?.let {
            failNextPut = null
            throw it
        }
        deferredPut.remove(tokenKey)?.let { gate ->
            withContext(NonCancellable) { gate.await() }
        }
        onPut?.invoke()
        tokens[tokenKey] = token
    }

    override suspend fun remove(tokenKey: String) {
        failNextRemove?.let {
            failNextRemove = null
            throw it
        }
        onRemove?.invoke()
        tokens.remove(tokenKey)
    }

    override suspend fun removeAllForDevice(deviceId: String) {
        failNextRemove?.let {
            failNextRemove = null
            throw it
        }
        onRemove?.invoke()
        tokens.keys.removeAll { it == deviceId || it.startsWith("$deviceId@") }
    }
}

private class FakeSavedCameraRepository(
    initial: List<Pair<String, Int>> = emptyList(),
) : SavedCameraRepository {
    override val addresses = MutableStateFlow(initial)
    val deferredAdd = mutableMapOf<Pair<String, Int>, CompletableDeferred<Unit>>()
    val deferredRemove = mutableMapOf<Pair<String, Int>, CompletableDeferred<Unit>>()
    var failNextAdd: IOException? = null
    var failNextRemove: IOException? = null
    var onAdd: (() -> Unit)? = null
    var onRemove: (() -> Unit)? = null

    override suspend fun add(host: String, port: Int) {
        failNextAdd?.let {
            failNextAdd = null
            throw it
        }
        deferredAdd.remove(host to port)?.await()
        onAdd?.invoke()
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
        deferredRemove.remove(host to port)?.await()
        onRemove?.invoke()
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

internal sealed interface FlatJsonValue {
    data class Str(val value: String) : FlatJsonValue
    data class Num(val raw: String) : FlatJsonValue
    data class Bool(val value: Boolean) : FlatJsonValue
}

internal class FlatJsonObject(
    private val fields: Map<String, FlatJsonValue>,
) {
    val keys: Set<String> get() = fields.keys

    operator fun contains(key: String): Boolean = key in fields
    fun string(key: String): String? = (fields[key] as? FlatJsonValue.Str)?.value
    fun long(key: String): Long? = (fields[key] as? FlatJsonValue.Num)?.raw?.toLongOrNull()
    fun double(key: String): Double? =
        (fields[key] as? FlatJsonValue.Num)?.raw?.toDoubleOrNull()?.takeIf(Double::isFinite)
    fun boolean(key: String): Boolean? = (fields[key] as? FlatJsonValue.Bool)?.value
}

/** Parses one flat firmware API v1 JSON object (no nesting, escapes, nulls, or duplicate keys). */
internal fun parseFlatJsonObject(body: String): FlatJsonObject? {
    if (body.isEmpty() || body.encodeToByteArray().size > MAX_COMMAND_BYTES || '\\' in body) {
        return null
    }
    return FlatJsonParser(body).parseObject()
}

private class FlatJsonParser(private val text: String) {
    private var index = 0

    fun parseObject(): FlatJsonObject? {
        skipWhitespace()
        if (!consumeChar('{')) return null
        skipWhitespace()
        val fields = linkedMapOf<String, FlatJsonValue>()
        if (consumeChar('}')) {
            skipWhitespace()
            return if (index == text.length) FlatJsonObject(fields) else null
        }
        while (true) {
            if (!parseFieldInto(fields)) return null
            skipWhitespace()
            if (consumeChar('}')) break
            if (!consumeChar(',')) return null
            skipWhitespace()
        }
        skipWhitespace()
        return if (index == text.length) FlatJsonObject(fields) else null
    }

    private fun parseFieldInto(fields: MutableMap<String, FlatJsonValue>): Boolean {
        if (fields.size >= MAX_FLAT_JSON_FIELDS) return false
        val key = parseString() ?: return false
        if (key in fields) return false
        skipWhitespace()
        if (!consumeChar(':')) return false
        skipWhitespace()
        val value = parsePrimitive() ?: return false
        fields[key] = value
        return true
    }

    private fun parsePrimitive(): FlatJsonValue? {
        if (index >= text.length) return null
        return when (text[index]) {
            '"' -> parseString()?.let(FlatJsonValue::Str)
            't', 'f' -> parseBoolean()
            '-', in '0'..'9' -> parseNumber()
            else -> null
        }
    }

    private fun parseString(): String? {
        if (!consumeChar('"')) return null
        val start = index
        while (index < text.length) {
            val ch = text[index]
            if (ch == '"') {
                val content = text.substring(start, index)
                index++
                return content
            }
            if (ch < ' ' || ch == '\\') return null
            index++
        }
        return null
    }

    private fun parseBoolean(): FlatJsonValue.Bool? = when {
        text.startsWith("true", index) && isTokenBoundary(index + 4) -> {
            index += 4
            FlatJsonValue.Bool(true)
        }
        text.startsWith("false", index) && isTokenBoundary(index + 5) -> {
            index += 5
            FlatJsonValue.Bool(false)
        }
        else -> null
    }

    private fun parseNumber(): FlatJsonValue.Num? {
        val start = index
        while (index < text.length && text[index] in NUMBER_CHARS) {
            index++
        }
        if (index == start || !isTokenBoundary(index)) return null
        val raw = text.substring(start, index)
        if (!NUMBER_PATTERN.matches(raw)) return null
        val parsed = raw.toDoubleOrNull() ?: return null
        return if (parsed.isFinite()) FlatJsonValue.Num(raw) else null
    }

    private fun isTokenBoundary(pos: Int): Boolean =
        pos >= text.length || text[pos] == ',' || text[pos] == '}' || text[pos].isJsonWhitespace()

    private fun skipWhitespace() {
        while (index < text.length && text[index].isJsonWhitespace()) index++
    }

    private fun consumeChar(expected: Char): Boolean {
        if (index >= text.length || text[index] != expected) return false
        index++
        return true
    }

    private fun Char.isJsonWhitespace(): Boolean =
        this == ' ' || this == '\t' || this == '\r' || this == '\n'

    private companion object {
        const val MAX_FLAT_JSON_FIELDS = 24
        const val NUMBER_CHARS = "-+0123456789.eE"
        val NUMBER_PATTERN = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")
    }
}

internal class ScriptedTransport : CamxTransport {
    var epoch = 100L
    var seq = 0L
    var armed = false
    var referenced = true
    var stopped = false
    var moving = false
    var jogging = false
    var fault = "ok"
    var panDegrees = 0.0
    var tiltDegrees = 0.0
    var settingsDirty = false
    var motion: MotionScales = MotionScales()
    val presets: MutableList<Preset> = MutableList(PRESET_SLOTS) { Preset() }
    var onCommand: (suspend (String) -> Reply?)? = null

    private var jogVector: Pair<Double, Double> = ZERO_JOG

    override suspend fun readState(): Reply = Reply.State(200, snapshot())

    override suspend fun command(body: String): Reply {
        onCommand?.invoke(body)?.let { return it }
        val json = parseFlatJsonObject(body) ?: return reply(400, "invalid")
        val op = json.string("op") ?: return reply(400, "invalid")
        val allowedKeys = ALLOWED_KEYS[op] ?: return reply(400, "invalid")
        if (!json.keys.all { it in allowedKeys }) return reply(400, "invalid")
        if (op == "stop") return applyStop()

        val commandEpoch = json.long("epoch") ?: return reply(400, "invalid")
        val commandSeq = json.long("seq") ?: return reply(400, "invalid")
        if (commandEpoch !in 0L..MAX_SEQ || commandSeq !in 1L..MAX_SEQ) {
            return reply(400, "invalid")
        }
        if (commandEpoch != epoch || commandSeq <= seq) {
            return reply(409, "stale")
        }
        seq = commandSeq
        return dispatchOp(op, json)
    }

    fun snapshot(stopped: Boolean = this.stopped, result: String = "ok") = DeviceState(
        apiMinor = 1,
        result = result,
        epoch = epoch,
        seq = seq,
        armed = armed,
        referenced = referenced,
        stopped = stopped,
        moving = moving,
        jogging = jogging,
        fault = fault,
        settingsDirty = settingsDirty,
        motion = motion,
        axes = listOf(
            Axis(panDegrees, minimum = PAN_MIN, maximum = PAN_MAX),
            Axis(tiltDegrees, minimum = TILT_MIN, maximum = TILT_MAX),
        ),
        presets = presets.toList(),
    )

    private fun dispatchOp(op: String, json: FlatJsonObject): Reply = when (op) {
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

    // Mirrors firmware controller.hpp stop(): fault "stopped", and interrupted motion loses the reference.
    private fun applyStop(): Reply = ok {
        if (moving || jogging) referenced = false
        stopped = true
        fault = "stopped"
        jogging = false
        jogVector = ZERO_JOG
        moving = false
        rotate()
    }

    private fun applyReference(json: FlatJsonObject): Reply {
        if (armed) return reply(409, "busy")
        val pan = json.double("pan") ?: return reply(400, "invalid")
        val tilt = json.double("tilt") ?: return reply(400, "invalid")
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
        jogging = false
        jogVector = ZERO_JOG
        moving = false
        settingsDirty = false
        rotate()
    }

    private fun applyJog(json: FlatJsonObject): Reply {
        if (stopped) return reply(409, "stopped")
        if (!armed) return reply(409, "not_armed")
        val pan = json.double("pan") ?: return reply(400, "invalid")
        val tilt = json.double("tilt") ?: return reply(400, "invalid")
        if (!isValidJogComponent(pan) || !isValidJogComponent(tilt)) {
            return reply(400, "range")
        }
        val requested = pan to tilt
        return when {
            requested == ZERO_JOG -> ok {
                val wasActive = moving || jogging
                jogging = false
                jogVector = ZERO_JOG
                moving = wasActive
            }
            jogging && requested == jogVector -> ok {}
            moving || jogging -> reply(409, "busy")
            else -> ok {
                jogging = true
                jogVector = requested
                moving = true
            }
        }
    }

    private fun applyCenter(json: FlatJsonObject): Reply {
        validateOptionalMoveOptions(json)?.let { return it }
        return when {
            stopped -> reply(409, "stopped")
            !armed -> reply(409, "not_armed")
            moving || jogging -> reply(409, "busy")
            else -> ok {
                panDegrees = 0.0
                tiltDegrees = 0.0
            }
        }
    }

    private fun applyPresetMove(json: FlatJsonObject): Reply {
        val slot = json.validSlot() ?: return reply(400, "invalid")
        validateOptionalMoveOptions(json)?.let { return it }
        val preset = presets[slot]
        if (!preset.valid) return reply(400, "invalid")
        return when {
            stopped -> reply(409, "stopped")
            !armed -> reply(409, "not_armed")
            moving || jogging -> reply(409, "busy")
            else -> ok {
                panDegrees = preset.pan
                tiltDegrees = preset.tilt
            }
        }
    }

    private fun applyPresetSave(json: FlatJsonObject): Reply {
        val slot = json.validSlot() ?: return reply(400, "invalid")
        val name = if ("name" in json) {
            json.string("name") ?: return reply(400, "invalid")
        } else {
            presets[slot].name
        }
        if (!isValidPresetName(name)) return reply(400, "invalid")
        return when {
            !referenced -> reply(409, "not_referenced")
            moving || jogging -> reply(409, "busy")
            else -> ok {
                presets[slot] = Preset(valid = true, pan = panDegrees, tilt = tiltDegrees, name = name)
                if (armed) settingsDirty = true
            }
        }
    }

    private fun applyPresetClear(json: FlatJsonObject): Reply {
        val slot = json.validSlot() ?: return reply(400, "invalid")
        return ok {
            presets[slot] = Preset()
            if (armed) settingsDirty = true
        }
    }

    private fun applyMotion(json: FlatJsonObject): Reply {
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

    private fun validateOptionalMoveOptions(json: FlatJsonObject): Reply? {
        if ("speed" in json) {
            val speed = json.double("speed") ?: return reply(400, "invalid")
            if (speed !in SPEED_SCALE_MIN..SPEED_SCALE_MAX) return reply(400, "range")
        }
        if ("retarget" in json && json.boolean("retarget") == null) {
            return reply(400, "invalid")
        }
        return null
    }

    private fun readOptionalScale(json: FlatJsonObject, key: String, fallback: Double): Double? =
        if (key in json) json.double(key) else fallback

    private fun FlatJsonObject.validSlot(): Int? {
        val slot = long("slot") ?: return null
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

    private fun reply(status: Int, result: String): Reply =
        Reply.State(status, snapshot(result = result))

    private companion object {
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
