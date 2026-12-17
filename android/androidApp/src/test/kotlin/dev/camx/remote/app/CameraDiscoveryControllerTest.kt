package dev.camx.remote.app

import dev.camx.remote.app.ui.SIGNAL_FADING_MS
import dev.camx.remote.discovery.BEACON_EXPIRY_MS
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.MAX_DISCOVERED_DEVICES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CameraDiscoveryControllerTest {

    private fun sampleBeacon(id: String, name: String, host: String): Datagram =
        Datagram(
            payload = """{"camx":1,"model":"CAMX Mini","name":"$name","id":"$id","fw":"camx-mini-1.3.0","api":1,"api_minor":1,"http":80}"""
                .encodeToByteArray(),
            sourceHost = host,
        )

    private fun cameraId(index: Int): String = index.toString(16).padStart(12, '0')

    private fun cameraHost(index: Int): String = "192.168.${index / 250}.${(index % 250) + 1}"

    private fun runDiscoveryTest(
        initialSaved: List<Pair<String, Int>> = emptyList(),
        beaconFlowProvider: () -> Flow<Datagram> = { MutableSharedFlow() },
        defaultScheduler: TestCoroutineScheduler? = null,
        onClockRead: () -> Unit = {},
        block: suspend TestScope.(CameraDiscoveryController) -> Unit,
    ) = runTest {
        val parentDispatcher = StandardTestDispatcher(testScheduler)
        val defaultDispatcher = StandardTestDispatcher(defaultScheduler ?: testScheduler)
        val parentScope = CoroutineScope(SupervisorJob() + parentDispatcher)
        val saved = InMemorySavedCameraRepository(initialSaved)
        val controller = CameraDiscoveryController(
            parentScope = parentScope,
            savedCameras = saved,
            beaconFlowProvider = beaconFlowProvider,
            clock = {
                onClockRead()
                testScheduler.currentTime
            },
            defaultDispatcher = defaultDispatcher,
            onStorageError = {},
        )
        try {
            block(controller)
        } finally {
            controller.clear()
            parentScope.cancel()
            runCurrent()
            defaultScheduler?.runCurrent()
        }
    }

    @Test
    fun beaconBurstRetainsSixteenDistinctCamerasUnderBackpressure() {
        val burstCount = 16
        val defaultScheduler = TestCoroutineScheduler()
        val expectedIds = (0 until burstCount).map(::cameraId).toSet()

        runDiscoveryTest(
            beaconFlowProvider = {
                flow {
                    for (index in 0 until burstCount) {
                        emit(sampleBeacon(cameraId(index), "cam-$index", cameraHost(index)))
                    }
                }
            },
            defaultScheduler = defaultScheduler,
        ) { controller ->
            controller.start()
            runCurrent()
            assertTrue(
                controller.uiState.value.devices.isEmpty(),
                "beacons must not be parsed until defaultDispatcher runs",
            )

            defaultScheduler.runCurrent()
            runCurrent()

            val discoveredKeys = controller.uiState.value.devices.map { it.key }.toSet()
            assertEquals(burstCount, discoveredKeys.size)
            assertEquals(expectedIds, discoveredKeys)
        }
    }

    @Test
    fun beaconBurstPastSixtyFourDropsOldestCleanlyWithoutBlocking() {
        // Strictly exceeds buffer(64) + flowOn(64) = 128 so SUSPEND or a missing buffer blocks upstream.
        val totalBurst = MAX_DISCOVERED_DEVICES * 2 + 16
        val defaultScheduler = TestCoroutineScheduler()
        val droppedCount = totalBurst - MAX_DISCOVERED_DEVICES
        val expectedNewestIds = (droppedCount until totalBurst).map(::cameraId).toSet()
        val expectedDroppedIds = (0 until droppedCount).map(::cameraId).toSet()
        var upstreamCompleted = false
        var clockReads = 0

        runDiscoveryTest(
            beaconFlowProvider = {
                flow {
                    for (index in 0 until totalBurst) {
                        emit(sampleBeacon(cameraId(index), "cam-$index", cameraHost(index)))
                    }
                    upstreamCompleted = true
                }
            },
            defaultScheduler = defaultScheduler,
            onClockRead = { clockReads++ },
        ) { controller ->
            controller.start()
            runCurrent()
            val clockReadsBeforeDrain = clockReads

            // Run only defaultDispatcher while parentScope stays paused: DROP_OLDEST must never suspend upstream.
            defaultScheduler.runCurrent()
            assertTrue(
                upstreamCompleted,
                "DROP_OLDEST buffer must let upstream finish all $totalBurst beacons while parentScope is paused",
            )
            assertEquals(
                clockReadsBeforeDrain,
                clockReads,
                "downstream collector must stay paused before parentScope drains",
            )
            assertTrue(controller.uiState.value.devices.isEmpty())

            // Drain downstream registry updates without advancing virtual time (no freshness ticks).
            repeat(3) {
                runCurrent()
                defaultScheduler.runCurrent()
            }
            val clockReadsDuringDrain = clockReads - clockReadsBeforeDrain
            assertTrue(
                clockReadsDuringDrain in MAX_DISCOVERED_DEVICES until totalBurst,
                "DROP_OLDEST must drop excess beacons before registry.onBeacon; saw $clockReadsDuringDrain clock reads for $totalBurst beacons",
            )

            val discoveredKeys = controller.uiState.value.devices.map { it.key }.toSet()
            assertEquals(MAX_DISCOVERED_DEVICES, discoveredKeys.size)
            assertEquals(expectedNewestIds, discoveredKeys)
            assertTrue(discoveredKeys.none { it in expectedDroppedIds })
        }
    }

    @Test
    fun beaconParsingExecutesOnDefaultDispatcherOffCallerThread() = runBlocking {
        val callerThread = AtomicReference<Thread?>()
        val defaultThread = AtomicReference<Thread?>()
        val callerDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "camx-discovery-caller-test").apply {
                isDaemon = true
                callerThread.set(this)
            }
        }.asCoroutineDispatcher()
        val defaultDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "camx-discovery-default-test").apply {
                isDaemon = true
                defaultThread.set(this)
            }
        }.asCoroutineDispatcher()

        val upstreamThreads = CopyOnWriteArrayList<Thread>()
        val downstreamClockThreads = CopyOnWriteArrayList<Thread>()
        val parentScope = CoroutineScope(SupervisorJob() + callerDispatcher)
        val saved = InMemorySavedCameraRepository()
        val targetId = "a1b2c3d4e5f6"
        val controller = CameraDiscoveryController(
            parentScope = parentScope,
            savedCameras = saved,
            beaconFlowProvider = {
                flow {
                    upstreamThreads += Thread.currentThread()
                    emit(sampleBeacon(targetId, "cam-offthread", "192.168.1.40"))
                }
            },
            clock = {
                downstreamClockThreads += Thread.currentThread()
                1_000L
            },
            defaultDispatcher = defaultDispatcher,
            onStorageError = {},
        )

        try {
            withContext(callerDispatcher) {
                controller.start()
            }

            val uiState = withTimeout(5_000L) {
                controller.uiState.first { state -> state.devices.any { it.key == targetId } }
            }
            assertEquals("cam-offthread", uiState.devices.single { it.key == targetId }.name)

            val expectedCallerThread = assertNotNull(callerThread.get())
            val expectedDefaultThread = assertNotNull(defaultThread.get())
            assertTrue(upstreamThreads.isNotEmpty(), "beacon flow must emit on defaultDispatcher")
            assertTrue(
                upstreamThreads.all { it === expectedDefaultThread },
                "beacon flow and parseBeacon must run on defaultDispatcher, saw ${upstreamThreads.map(Thread::getName)}",
            )
            assertTrue(
                upstreamThreads.none { it === expectedCallerThread },
                "beacon flow and parseBeacon must not run on caller thread",
            )
            assertTrue(
                downstreamClockThreads.isNotEmpty() && downstreamClockThreads.all { it === expectedCallerThread },
                "registry updates must stay on parentScope dispatcher, saw ${downstreamClockThreads.map(Thread::getName)}",
            )
        } finally {
            try {
                withContext(callerDispatcher) {
                    controller.clear()
                }
            } finally {
                parentScope.cancel()
                callerDispatcher.close()
                defaultDispatcher.close()
            }
        }
    }

    @Test
    fun midDiscoveryIoExceptionSetsErrorFadesExpiresBeaconAndTerminatesFreshnessLoop() {
        val errorGate = CompletableDeferred<Unit>()
        var clockReads = 0
        val discoveredId = "a1b2c3d4e5f6"

        runDiscoveryTest(
            initialSaved = listOf("192.168.1.10" to 80),
            beaconFlowProvider = {
                flow {
                    emit(sampleBeacon(discoveredId, "cam-studio", "192.168.1.40"))
                    errorGate.await()
                    throw IOException("network interface down")
                }
            },
            onClockRead = { clockReads++ },
        ) { controller ->
            controller.start()
            runCurrent()

            assertNull(controller.uiState.value.discoveryError)
            assertEquals(
                listOf(discoveredId, "ip:192.168.1.10:80"),
                controller.uiState.value.devices.map { it.key },
            )
            assertFalse(controller.uiState.value.devices.first { it.key == discoveredId }.isFading)

            // Socket fails 1 s after initial beacon: error banner appears while beacon stays live until SIGNAL_FADING_MS.
            advanceTimeBy(1_000L)
            errorGate.complete(Unit)
            runCurrent()
            assertNotNull(controller.uiState.value.discoveryError)
            assertFalse(controller.uiState.value.devices.first { it.key == discoveredId }.isFading)

            // Crossing SIGNAL_FADING_MS transitions the discovered camera to fading despite socket failure.
            advanceTimeBy(SIGNAL_FADING_MS - 1_000L)
            runCurrent()
            assertTrue(controller.uiState.value.devices.first { it.key == discoveredId }.isFading)

            // Crossing BEACON_EXPIRY_MS expires the discovered camera while keeping the manual camera.
            advanceTimeBy(BEACON_EXPIRY_MS - SIGNAL_FADING_MS)
            runCurrent()
            assertEquals(
                listOf("ip:192.168.1.10:80"),
                controller.uiState.value.devices.map { it.key },
            )
            assertNotNull(controller.uiState.value.discoveryError)

            // Once no non-manual beacons remain and discoveryJob is inactive, freshnessJob terminates cleanly.
            val clockReadsAfterExpiry = clockReads
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(
                clockReadsAfterExpiry,
                clockReads,
                "freshnessJob must stop ticking once discovery fails and no non-manual cameras remain",
            )
        }
    }

    /** One beacon per collection, then holds the "socket" open; counts opens and live collectors. */
    private class CountingBeaconSource(private val beacon: Datagram) {
        var opened = 0
            private set
        var live = 0
            private set

        fun flow(): Flow<Datagram> = flow {
            opened++
            live++
            try {
                emit(beacon)
                awaitCancellation()
            } finally {
                live--
            }
        }
    }

    @Test
    fun blockedLocalNetworkKeepsDiscoveryPausedWithReasonUntilGranted() {
        val source = CountingBeaconSource(sampleBeacon(cameraId(1), "cam-1", cameraHost(1)))
        runDiscoveryTest(beaconFlowProvider = source::flow) { controller ->
            controller.setLocalNetworkAccess(granted = false)
            controller.start()
            runCurrent()
            assertEquals(0, source.opened, "no UDP socket while ACCESS_LOCAL_NETWORK is denied")
            assertEquals(MSG_LOCAL_NETWORK_BLOCKED, controller.uiState.value.discoveryError)
            assertTrue(controller.uiState.value.localNetworkBlocked)
            assertTrue(controller.isLocalNetworkBlocked)

            controller.setLocalNetworkAccess(granted = true)
            runCurrent()
            assertEquals(1, source.opened, "a grant resumes the pending discovery request")
            assertNull(controller.uiState.value.discoveryError)
            assertFalse(controller.uiState.value.localNetworkBlocked)
            assertFalse(controller.isLocalNetworkBlocked)
            assertEquals(listOf(cameraId(1)), controller.uiState.value.devices.map { it.key })

            controller.setLocalNetworkAccess(granted = true)
            runCurrent()
            assertEquals(1, source.opened, "repeated grant reports must not restart discovery")
        }
    }

    @Test
    fun revokingLocalNetworkStopsRunningDiscoveryAndKeepsListedCamerasExpiring() {
        val source = CountingBeaconSource(sampleBeacon(cameraId(2), "cam-2", cameraHost(2)))
        runDiscoveryTest(beaconFlowProvider = source::flow) { controller ->
            controller.start()
            runCurrent()
            assertEquals(1, source.live)

            controller.setLocalNetworkAccess(granted = false)
            runCurrent()
            assertEquals(0, source.live, "blocking must cancel the beacon collector")
            assertEquals(MSG_LOCAL_NETWORK_BLOCKED, controller.uiState.value.discoveryError)

            advanceTimeBy(BEACON_EXPIRY_MS + 1_000L)
            runCurrent()
            assertTrue(controller.uiState.value.devices.isEmpty(), "freshness loop still expires stale cameras")
        }
    }

    @Test
    fun grantWithoutPendingRequestOnlyClearsTheReason() {
        val source = CountingBeaconSource(sampleBeacon(cameraId(3), "cam-3", cameraHost(3)))
        runDiscoveryTest(beaconFlowProvider = source::flow) { controller ->
            controller.start()
            controller.stop()
            controller.setLocalNetworkAccess(granted = false)
            controller.setLocalNetworkAccess(granted = true)
            runCurrent()
            assertEquals(0, source.opened, "Discover screen is not showing, so nothing restarts")
            assertNull(controller.uiState.value.discoveryError)
        }
    }

    @Test
    fun localNetworkPermissionIsOnlyRequiredFromApi37AndIsDeclared() {
        assertFalse(isLocalNetworkPermissionRequired(LOCAL_NETWORK_PERMISSION_MIN_SDK - 1))
        assertTrue(isLocalNetworkPermissionRequired(LOCAL_NETWORK_PERMISSION_MIN_SDK))
        assertEquals("android.permission.ACCESS_LOCAL_NETWORK", ACCESS_LOCAL_NETWORK_PERMISSION)
        // Unit tests run from the module directory; a runtime request for an undeclared permission is denied.
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "<uses-permission android:name=\"$ACCESS_LOCAL_NETWORK_PERMISSION\" />" in manifest,
            "manifest must declare $ACCESS_LOCAL_NETWORK_PERMISSION",
        )
    }

    private class InMemorySavedCameraRepository(
        initial: List<Pair<String, Int>> = emptyList(),
    ) : SavedCameraRepository {
        override val addresses = MutableStateFlow(initial)

        override suspend fun add(host: String, port: Int) {
            val pair = host to port
            if (pair !in addresses.value) addresses.value = addresses.value + pair
        }

        override suspend fun remove(host: String, port: Int) {
            addresses.value = addresses.value.filterNot { it == (host to port) }
        }
    }
}
