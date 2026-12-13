package dev.camx.remote.app

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.camx.remote.app.ui.DiscoverAction
import dev.camx.remote.app.ui.DiscoverUiState
import dev.camx.remote.app.ui.RemoteAction
import dev.camx.remote.app.ui.RemoteRouteState
import dev.camx.remote.app.ui.SIGNAL_FADING_MS
import dev.camx.remote.app.ui.toDiscoverDeviceItem
import dev.camx.remote.app.ui.toRemoteRouteState
import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.isValidApiToken
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.isValidPresetName
import dev.camx.remote.protocol.parseBeacon
import dev.camx.remote.session.SessionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal data class CamxUiState(
    val devices: List<FoundDevice> = emptyList(),
    val discoveryError: String? = null,
    val activeDevice: FoundDevice? = null,
    val sessionState: SessionState? = null,
    val tokenRequest: FoundDevice? = null,
) {
    init {
        require((activeDevice == null) == (sessionState == null)) {
            "activeDevice and sessionState must be set together"
        }
    }
}

sealed interface CamxUiEffect {
    data class ShowMessage(val text: String) : CamxUiEffect
}

class CamxViewModel internal constructor(
    private val tokenRepository: TokenRepository,
    private val savedCameras: SavedCameraRepository,
    private val beaconFlowProvider: () -> Flow<Datagram>,
    transportFactory: (FoundDevice, String) -> CamxTransport,
    private val clock: () -> Long,
    // Process-scoped ProcessLifecycleOwner lifecycle, never an Activity lifecycle.
    @Suppress("StaticFieldLeak")
    private val processLifecycle: Lifecycle,
    onClose: () -> Unit = {},
    cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    sessionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val registry = DeviceRegistry()
    private val _discoveryError = MutableStateFlow<String?>(null)
    private val _freshnessTick = MutableStateFlow(0L)
    private val _tokenRequest = MutableStateFlow<FoundDevice?>(null)

    private val discoveryJob = SingleFlightJob()
    private val connectJob = SingleFlightJob()
    private val savedCamerasJob = SingleFlightJob()
    private val storageMutex = Mutex()
    private var connectingAttempt: ConnectingAttempt? = null
    private val connectingDeviceKey: String? get() = connectingAttempt?.deviceKey

    private val sessionController = CameraSessionController(
        parentScope = viewModelScope,
        transportFactory = transportFactory,
        clock = clock,
        isForeground = { processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
        onClose = onClose,
        sessionDispatcher = sessionDispatcher,
        cleanupDispatcher = cleanupDispatcher,
    )

    private val _uiState = MutableStateFlow(CamxUiState())
    internal val uiState: StateFlow<CamxUiState> = _uiState.asStateFlow()

    val discoverUiState: StateFlow<DiscoverUiState> = combine(
        registry.devices,
        _discoveryError,
        _freshnessTick,
    ) { devices, discoveryError, _ ->
        val nowMs = clock()
        DiscoverUiState(
            devices = devices.map { toDiscoverDeviceItem(it, nowMs, SIGNAL_FADING_MS) },
            discoveryError = discoveryError,
        )
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DiscoverUiState())

    internal val remoteRouteState: StateFlow<RemoteRouteState?> = sessionController.activeSession
        .map { active -> active?.let { toRemoteRouteState(it.device, it.state) } }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeDevice: StateFlow<FoundDevice?> = remoteRouteState
        .map { it?.device }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val tokenRequest: StateFlow<FoundDevice?> = _tokenRequest.asStateFlow()

    // Explicit capacity: Channel.BUFFERED with non-SUSPEND overflow shrinks to capacity 1 in kotlinx.coroutines.
    private val _effects = Channel<CamxUiEffect>(
        capacity = EFFECT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val effects: Flow<CamxUiEffect> = _effects.receiveAsFlow()

    // Process-level, so a rotation does not count as leaving the app.
    private val foregroundObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            sessionController.onForeground()
        }

        override fun onStop(owner: LifecycleOwner) {
            onProcessBackground()
        }
    }

    init {
        processLifecycle.addObserver(foregroundObserver)
        observeUiStateSources()
        observeSessionNotices()
        ensureSavedCamerasObserved()
    }

    internal fun onDiscoverAction(action: DiscoverAction) {
        when (action) {
            DiscoverAction.StartDiscovery -> startDiscovery()
            DiscoverAction.StopDiscovery -> stopDiscovery()
            is DiscoverAction.Connect -> findDevice(action.deviceKey)?.let(::connect)
            is DiscoverAction.Forget -> findDevice(action.deviceKey)?.let(::forget)
            is DiscoverAction.AddManual -> {
                parseManualAddress("${action.host}:${action.port}")?.let { (host, port) ->
                    addManualDevice(host, port)
                }
            }
        }
    }

    internal fun onRemoteAction(action: RemoteAction) {
        when (action) {
            RemoteAction.Disconnect -> disconnect()
            RemoteAction.RequestToken -> sessionController.activeSession.value?.device?.let(::requestToken)
            RemoteAction.Arm -> send(Command.Arm)
            RemoteAction.Disarm -> send(Command.Disarm)
            is RemoteAction.SetReference -> {
                if (action.pan.isFinite() && action.tilt.isFinite()) {
                    send(Command.Reference(action.pan, action.tilt))
                }
            }
            RemoteAction.Center -> send(Command.Center)
            is RemoteAction.SetSpeed -> {
                if (action.speed.isFinite() && action.speed in SPEED_SCALE_MIN..SPEED_SCALE_MAX) {
                    send(Command.Motion(action.speed))
                }
            }
            is RemoteAction.RecallPreset -> {
                if (action.slot in 0 until PRESET_SLOTS) {
                    send(Command.PresetMove(action.slot))
                }
            }
            is RemoteAction.SavePreset -> {
                if (action.slot in 0 until PRESET_SLOTS && isValidPresetName(action.name)) {
                    send(Command.PresetSave(action.slot, action.name))
                }
            }
            is RemoteAction.ClearPreset -> {
                if (action.slot in 0 until PRESET_SLOTS) {
                    send(Command.PresetClear(action.slot))
                }
            }
            RemoteAction.Stop -> stop()
            is RemoteAction.Jog -> jog(action.vector)
            is RemoteAction.Nudge -> nudge(action.vector)
            RemoteAction.OpenReference,
            is RemoteAction.EditPreset,
            -> Unit
        }
    }

    fun startDiscovery() {
        ensureSavedCamerasObserved()
        if (discoveryJob.isActive) return
        setDiscoveryError(null)
        discoveryJob.launchIfIdle(viewModelScope) {
            val freshnessJob = launch {
                var tick = 0L
                while (isActive) {
                    val nowMs = clock()
                    if (tick % EXPIRY_TICK_DIVISOR == 0L) {
                        registry.expire(nowMs)
                    }
                    if (registry.devices.value.any { !it.isManual }) {
                        _freshnessTick.value += 1L
                    }
                    tick++
                    delay(FRESHNESS_TICK_MS)
                }
            }
            try {
                beaconFlowProvider()
                    .buffer(capacity = Channel.BUFFERED, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                    .mapNotNull { datagram -> parseBeacon(datagram.payload, datagram.sourceHost) }
                    .flowOn(defaultDispatcher)
                    .collect { beacon ->
                        registry.onBeacon(beacon, clock())
                    }
            } catch (_: IOException) {
                setDiscoveryError(MSG_DISCOVERY_UNAVAILABLE)
            } catch (_: SecurityException) {
                setDiscoveryError(MSG_DISCOVERY_UNAVAILABLE)
            } finally {
                freshnessJob.cancel()
            }
        }
    }

    fun stopDiscovery() {
        discoveryJob.cancel()
    }

    /** Returns false when the text is not an IPv4 address with optional port. */
    fun addManual(input: String): Boolean {
        val (host, port) = parseManualAddress(input) ?: return false
        addManualDevice(host, port)
        return true
    }

    private fun addManualDevice(host: String, port: Int) {
        val device = FoundDevice.manual(host, port)
        viewModelScope.launch {
            var saved = false
            storageMutex.withLock {
                try {
                    savedCameras.add(host, port)
                    saved = true
                } catch (_: IOException) {
                    emitMessage(MSG_SAVE_CAMERA_FAILED)
                }
            }
            if (saved) {
                ensureSavedCamerasObserved()
            }
        }
        connect(device)
    }

    private fun findDevice(deviceKey: String): FoundDevice? =
        registry.devices.value.firstOrNull { it.key == deviceKey }

    /** Removes a camera added by IP from the list, with its stored token. */
    fun forget(device: FoundDevice) {
        if (!device.isManual) return
        if (_tokenRequest.value?.key == device.key) {
            setTokenRequest(null)
        }
        if (connectingDeviceKey == device.key) {
            cancelConnect()
        }
        if (sessionController.activeSession.value?.device?.key == device.key) {
            disconnect()
        }
        viewModelScope.launch {
            var removed = false
            storageMutex.withLock {
                try {
                    savedCameras.remove(device.host, device.port)
                    removed = true
                } catch (_: IOException) {
                    emitMessage(MSG_FORGET_CAMERA_FAILED)
                    return@withLock
                }
                try {
                    tokenRepository.remove(device.key)
                } catch (_: IOException) {
                    emitMessage(MSG_REMOVE_TOKEN_FAILED)
                }
            }
            if (removed) {
                ensureSavedCamerasObserved()
            }
        }
    }

    fun connect(device: FoundDevice) {
        launchConnect(device) {
            val token = storageMutex.withLock {
                try {
                    tokenRepository.get(device.key)
                } catch (_: IOException) {
                    emitMessage(MSG_READ_TOKEN_FAILED)
                    null
                }
            }
            ensureActive()
            if (token == null || !isValidApiToken(token)) {
                setTokenRequest(device)
            } else {
                open(device, token)
            }
        }
    }

    fun requestToken(device: FoundDevice) {
        setTokenRequest(device)
    }

    fun dismissToken() {
        setTokenRequest(null)
    }

    fun submitToken(device: FoundDevice, token: String) {
        cancelConnect()
        if (!isValidApiToken(token)) {
            emitMessage(MSG_INVALID_TOKEN)
            return
        }
        setTokenRequest(null)
        launchConnect(device) {
            storageMutex.withLock {
                try {
                    tokenRepository.put(device.key, token)
                } catch (_: IOException) {
                    emitMessage(MSG_SAVE_TOKEN_FAILED)
                }
            }
            ensureActive()
            open(device, token)
        }
    }

    /** Leaving the remote screen: STOP if this phone could be moving the head. */
    fun disconnect() {
        cancelConnect()
        sessionController.disconnect()
        syncUiState()
    }

    fun send(command: Command) {
        sessionController.send(command)
    }

    fun stop() {
        sessionController.stop()
    }

    fun jog(vector: JogVector) {
        sessionController.jog(vector)
    }

    /** Short jog for accessibility actions, where dragging is not practical. */
    fun nudge(vector: JogVector) {
        sessionController.nudge(vector)
    }

    override fun onCleared() {
        processLifecycle.removeObserver(foregroundObserver)
        cancelConnect()
        stopDiscovery()
        savedCamerasJob.cancel()
        _effects.close()
        sessionController.clear()
    }

    private fun open(device: FoundDevice, token: String) {
        stopDiscovery()
        sessionController.open(device, token)
        syncUiState()
    }

    private fun launchConnect(device: FoundDevice, block: suspend CoroutineScope.() -> Unit) {
        cancelConnect()
        val attempt = ConnectingAttempt(device.key)
        connectingAttempt = attempt
        connectJob.replace(viewModelScope) {
            try {
                block()
            } finally {
                if (connectingAttempt === attempt) {
                    connectingAttempt = null
                }
            }
        }
    }

    private fun cancelConnect() {
        connectingAttempt = null
        connectJob.cancel()
    }

    private fun onProcessBackground() {
        cancelConnect()
        stopDiscovery()
        sessionController.onBackground()
    }

    private fun observeUiStateSources() {
        viewModelScope.launch {
            merge(
                registry.devices,
                _discoveryError,
                sessionController.activeSession,
                _tokenRequest,
            ).collect {
                syncUiState()
            }
        }
    }

    private fun observeSessionNotices() {
        viewModelScope.launch {
            sessionController.notices.collect(::emitMessage)
        }
    }

    private fun ensureSavedCamerasObserved() {
        savedCamerasJob.launchIfIdle(viewModelScope) {
            savedCameras.addresses
                .catch { e ->
                    if (e is IOException) {
                        emitMessage(MSG_READ_CAMERAS_FAILED)
                    } else {
                        throw e
                    }
                }
                .collect(registry::replaceManual)
        }
    }

    private fun setDiscoveryError(error: String?) {
        _discoveryError.value = error
        syncUiState()
    }

    private fun setTokenRequest(device: FoundDevice?) {
        _tokenRequest.value = device
        syncUiState()
    }

    private fun syncUiState() {
        val active = sessionController.activeSession.value
        _uiState.value = CamxUiState(
            devices = registry.devices.value,
            discoveryError = _discoveryError.value,
            activeDevice = active?.device,
            sessionState = active?.state,
            tokenRequest = _tokenRequest.value,
        )
    }

    private fun emitMessage(text: String) {
        _effects.trySend(CamxUiEffect.ShowMessage(text))
    }

    private class ConnectingAttempt(val deviceKey: String)

    private companion object {
        const val FRESHNESS_TICK_MS = 500L
        const val EXPIRY_TICK_DIVISOR = 2L
        const val EFFECT_BUFFER_CAPACITY = 64

        const val MSG_DISCOVERY_UNAVAILABLE =
            "Automatic discovery is unavailable on this network. Add the camera by IP."
        const val MSG_INVALID_TOKEN =
            "API token must contain printable ASCII characters without spaces."
        const val MSG_READ_CAMERAS_FAILED = "Could not load saved cameras."
        const val MSG_SAVE_CAMERA_FAILED = "Could not save camera on this device."
        const val MSG_FORGET_CAMERA_FAILED = "Could not remove saved camera."
        const val MSG_READ_TOKEN_FAILED = "Could not read saved API token."
        const val MSG_SAVE_TOKEN_FAILED = "Could not save API token on this device."
        const val MSG_REMOVE_TOKEN_FAILED = "Could not remove saved API token."
    }
}
