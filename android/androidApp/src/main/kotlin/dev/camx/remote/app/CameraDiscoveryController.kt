package dev.camx.remote.app

import dev.camx.remote.app.ui.DiscoverUiState
import dev.camx.remote.app.ui.SIGNAL_FADING_MS
import dev.camx.remote.app.ui.toDiscoverDeviceItem
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.MAX_DISCOVERED_DEVICES
import dev.camx.remote.protocol.parseBeacon
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import java.io.IOException

/**
 * Owns UDP beacon discovery, freshness/expiry ticking, and saved-camera registry reconciliation.
 */
internal class CameraDiscoveryController(
    private val parentScope: CoroutineScope,
    private val savedCameras: SavedCameraRepository,
    private val beaconFlowProvider: () -> Flow<Datagram>,
    private val clock: () -> Long,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onStorageError: (String) -> Unit,
) {
    private val registry = DeviceRegistry()
    private val _discoveryError = MutableStateFlow<String?>(null)
    private val _freshnessTick = MutableStateFlow(0L)
    private val _localNetworkBlocked = MutableStateFlow(false)

    private val discoveryJob = SingleFlightJob()
    private val freshnessJob = SingleFlightJob()
    private val savedCamerasJob = SingleFlightJob()

    // Confined to parentScope's dispatcher (Main), like the SingleFlightJob slots above.
    private var discoveryRequested = false

    /** Android 17+ without ACCESS_LOCAL_NETWORK: no LAN traffic at all, so cameras can neither be found nor reached. */
    val isLocalNetworkBlocked: Boolean get() = _localNetworkBlocked.value

    val uiState: StateFlow<DiscoverUiState> = combine(
        registry.devices,
        _discoveryError,
        _freshnessTick,
        _localNetworkBlocked,
    ) { devices, discoveryError, _, localNetworkBlocked ->
        val nowMs = clock()
        DiscoverUiState(
            devices = devices.map { toDiscoverDeviceItem(it, nowMs, SIGNAL_FADING_MS) },
            discoveryError = discoveryError,
            localNetworkBlocked = localNetworkBlocked,
        )
    }
        .distinctUntilChanged()
        .stateIn(parentScope, SharingStarted.Eagerly, DiscoverUiState())

    fun ensureSavedCamerasObserved() {
        savedCamerasJob.launchIfIdle(parentScope) {
            savedCameras.addresses
                .catch { e ->
                    if (e is IOException) {
                        onStorageError(MSG_READ_CAMERAS_FAILED)
                    } else {
                        throw e
                    }
                }
                .collect(registry::replaceManual)
        }
    }

    fun start() {
        discoveryRequested = true
        ensureSavedCamerasObserved()
        // While blocked, keep showing why; setLocalNetworkAccess(true) resumes the pending request.
        if (isLocalNetworkBlocked || discoveryJob.isActive) return
        _discoveryError.value = null
        discoveryJob.launchIfIdle(parentScope) {
            try {
                // Explicit capacity: Channel.BUFFERED with non-SUSPEND overflow shrinks to capacity 1.
                beaconFlowProvider()
                    .buffer(capacity = BEACON_BUFFER_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                    .mapNotNull { datagram -> parseBeacon(datagram.payload, datagram.sourceHost) }
                    .flowOn(defaultDispatcher)
                    .collect { beacon ->
                        registry.onBeacon(beacon, clock())
                    }
            } catch (_: IOException) {
                _discoveryError.value = MSG_DISCOVERY_UNAVAILABLE
            } catch (_: SecurityException) {
                _discoveryError.value = MSG_DISCOVERY_UNAVAILABLE
            }
        }
        // Decoupled from discoveryJob so previously discovered cameras still fade and expire after socket errors.
        launchFreshnessLoop()
    }

    fun stop() {
        discoveryRequested = false
        discoveryJob.cancel()
        freshnessJob.cancel()
    }

    /**
     * Android 17+ blocks LAN sockets for apps targeting API 37 until ACCESS_LOCAL_NETWORK is granted.
     * While blocked, discovery stays paused with an explanation instead of failing silently; a later
     * grant resumes discovery if the Discover screen still wants it.
     */
    fun setLocalNetworkAccess(granted: Boolean) {
        if (isLocalNetworkBlocked == !granted) return
        _localNetworkBlocked.value = !granted
        if (granted) {
            _discoveryError.value = null
            if (discoveryRequested) start()
        } else {
            // The freshness loop keeps running so already listed cameras still fade and expire.
            discoveryJob.cancel()
            _discoveryError.value = MSG_LOCAL_NETWORK_BLOCKED
        }
    }

    fun findDevice(deviceKey: String): FoundDevice? =
        registry.devices.value.firstOrNull { it.key == deviceKey }

    fun clear() {
        stop()
        savedCamerasJob.cancel()
    }

    private fun launchFreshnessLoop() {
        freshnessJob.launchIfIdle(parentScope) {
            var tick = 0L
            while (isActive) {
                val nowMs = clock()
                if (tick % EXPIRY_TICK_DIVISOR == 0L) {
                    registry.expire(nowMs)
                }
                val hasDiscovered = registry.devices.value.any { !it.isManual }
                if (hasDiscovered) {
                    _freshnessTick.value += 1L
                } else if (!discoveryJob.isActive) {
                    break
                }
                tick++
                delay(FRESHNESS_TICK_MS)
            }
        }
    }

    private companion object {
        const val FRESHNESS_TICK_MS = 500L
        const val EXPIRY_TICK_DIVISOR = 2L
        const val BEACON_BUFFER_CAPACITY = MAX_DISCOVERED_DEVICES

        const val MSG_DISCOVERY_UNAVAILABLE =
            "Automatic discovery is unavailable on this network. Add the camera by IP."
        const val MSG_READ_CAMERAS_FAILED = "Could not load saved cameras."
    }
}
