package dev.camx.remote.app

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.Reply
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.session.Link
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.IOException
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
        beaconProvider: () -> Flow<Datagram> = { MutableSharedFlow() },
        transportFactory: (FoundDevice, String) -> CamxTransport = { _, _ -> ScriptedTransport() },
        onClose: () -> Unit = {},
        block: suspend TestScope.(VmHarness) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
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
                savedCameras = saved,
                beaconFlowProvider = beaconProvider,
                transportFactory = transportFactory,
                clock = { testScheduler.currentTime },
                processLifecycle = lifecycle,
                onClose = {
                    closeCount++
                    onClose()
                },
                cleanupDispatcher = dispatcher,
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

    override suspend fun get(deviceKey: String): String? {
        deferredGet.remove(deviceKey)?.let { return it.await() }
        return tokens[deviceKey]
    }

    override suspend fun put(deviceKey: String, token: String) {
        tokens[deviceKey] = token
    }

    override suspend fun remove(deviceKey: String) {
        tokens.remove(deviceKey)
    }
}

private class FakeSavedCameraRepository(
    initial: List<Pair<String, Int>> = emptyList(),
) : SavedCameraRepository {
    override val addresses = MutableStateFlow(initial)
    var failNextAdd: IOException? = null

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
