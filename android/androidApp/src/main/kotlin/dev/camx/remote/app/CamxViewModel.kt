package dev.camx.remote.app

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.camx.remote.app.ui.DiscoverUiState
import dev.camx.remote.app.ui.RemoteRouteState
import dev.camx.remote.app.ui.toRemoteRouteState
import dev.camx.remote.beaconDatagrams
import dev.camx.remote.camxHttpClient
import dev.camx.remote.client.CamxClient
import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.isValidApiToken
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.parseBeacon
import dev.camx.remote.session.SessionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.time.TimeSource

data class CamxUiState(
    val devices: List<FoundDevice> = emptyList(),
    val discoveryError: String? = null,
    val activeDevice: FoundDevice? = null,
    val sessionState: SessionState? = null,
    val tokenRequest: FoundDevice? = null,
)

sealed interface CamxUiEffect {
    data class ShowMessage(val text: String) : CamxUiEffect
}

class CamxViewModel internal constructor(
    private val tokenRepository: TokenRepository,
    private val savedCameras: SavedCameraRepository,
    private val beaconFlowProvider: () -> Flow<Datagram>,
    transportFactory: (FoundDevice, String) -> CamxTransport,
    private val clock: () -> Long,
    processLifecycle: Lifecycle,
    onClose: () -> Unit = {},
    cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    sessionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val registry = DeviceRegistry()

    private val _uiState = MutableStateFlow(CamxUiState())
    val uiState: StateFlow<CamxUiState> = _uiState.asStateFlow()

    val discoverUiState: StateFlow<DiscoverUiState> = _uiState
        .map { state -> DiscoverUiState(devices = state.devices, discoveryError = state.discoveryError) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DiscoverUiState())

    // Declared before activeDevice so initial route state is populated before navigation renders RemoteScreen.
    val remoteRouteState: StateFlow<RemoteRouteState?> = _uiState
        .map { state -> state.activeDevice to state.sessionState }
        .distinctUntilChanged()
        .map { (device, session) ->
            if (device != null && session != null) toRemoteRouteState(device, session) else null
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeDevice: StateFlow<FoundDevice?> = _uiState
        .map { it.activeDevice }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val tokenRequest: StateFlow<FoundDevice?> = _uiState
        .map { it.tokenRequest }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _effects = Channel<CamxUiEffect>(Channel.BUFFERED)
    val effects: Flow<CamxUiEffect> = _effects.receiveAsFlow()

    private val discoveryJob = SingleFlightJob()
    private val connectJob = SingleFlightJob()

    private val sessionController = CameraSessionController(
        parentScope = viewModelScope,
        transportFactory = transportFactory,
        clock = clock,
        processLifecycle = processLifecycle,
        callbacks = SessionCallbacks(
            onStateChanged = { state -> _uiState.update { it.copy(sessionState = state) } },
            onNotice = ::emitMessage,
            onBackground = ::onProcessBackground,
            onClose = onClose,
        ),
        sessionDispatcher = sessionDispatcher,
        cleanupDispatcher = cleanupDispatcher,
    )

    init {
        observeRegistryDevices()
        observeSavedCameras()
    }

    fun now(): Long = clock()

    fun startDiscovery() {
        if (discoveryJob.isActive) return
        _uiState.update { it.copy(discoveryError = null) }
        discoveryJob.launchIfIdle(viewModelScope) {
            val expiryJob = launch {
                while (isActive) {
                    registry.expire(clock())
                    delay(EXPIRY_TICK_MS)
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
                _uiState.update { it.copy(discoveryError = MSG_DISCOVERY_UNAVAILABLE) }
            } catch (_: SecurityException) {
                _uiState.update { it.copy(discoveryError = MSG_DISCOVERY_UNAVAILABLE) }
            } finally {
                expiryJob.cancel()
            }
        }
    }

    fun stopDiscovery() {
        discoveryJob.cancel()
    }

    /** Returns false when the text is not an IPv4 address with optional port. */
    fun addManual(input: String): Boolean {
        val (host, port) = parseManualAddress(input) ?: return false
        val device = FoundDevice.manual(host, port)
        viewModelScope.launch {
            try {
                savedCameras.add(host, port)
            } catch (_: IOException) {
                emitMessage(MSG_SAVE_CAMERA_FAILED)
            }
        }
        connect(device)
        return true
    }

    /** Removes a camera added by IP from the list, with its stored token. */
    fun forget(device: FoundDevice) {
        if (!device.isManual) return
        _uiState.update { state ->
            if (state.tokenRequest?.key == device.key) state.copy(tokenRequest = null) else state
        }
        viewModelScope.launch {
            try {
                savedCameras.remove(device.host, device.port)
            } catch (_: IOException) {
                emitMessage(MSG_FORGET_CAMERA_FAILED)
                return@launch
            }
            try {
                tokenRepository.remove(device.key)
            } catch (_: IOException) {
                emitMessage(MSG_REMOVE_TOKEN_FAILED)
            }
        }
    }

    fun connect(device: FoundDevice) {
        connectJob.replace(viewModelScope) {
            val token = try {
                tokenRepository.get(device.key)
            } catch (_: IOException) {
                emitMessage(MSG_READ_TOKEN_FAILED)
                null
            }
            if (token == null || !isValidApiToken(token)) {
                _uiState.update { it.copy(tokenRequest = device) }
            } else {
                open(device, token)
            }
        }
    }

    fun requestToken(device: FoundDevice) {
        _uiState.update { it.copy(tokenRequest = device) }
    }

    fun dismissToken() {
        _uiState.update { it.copy(tokenRequest = null) }
    }

    fun submitToken(device: FoundDevice, token: String) {
        connectJob.cancel()
        if (!isValidApiToken(token)) {
            emitMessage(MSG_INVALID_TOKEN)
            return
        }
        _uiState.update { it.copy(tokenRequest = null) }
        connectJob.replace(viewModelScope) {
            try {
                tokenRepository.put(device.key, token)
            } catch (_: IOException) {
                emitMessage(MSG_SAVE_TOKEN_FAILED)
            }
            open(device, token)
        }
    }

    /** Leaving the remote screen: STOP if this phone could be moving the head. */
    fun disconnect() {
        connectJob.cancel()
        sessionController.disconnect()
        _uiState.update { it.copy(activeDevice = null, sessionState = null) }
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
        connectJob.cancel()
        stopDiscovery()
        _effects.close()
        sessionController.clear()
    }

    private fun open(device: FoundDevice, token: String) {
        stopDiscovery()
        sessionController.open(device, token) { initialState ->
            _uiState.update { it.copy(activeDevice = device, sessionState = initialState) }
        }
    }

    private fun onProcessBackground() {
        connectJob.cancel()
        stopDiscovery()
    }

    private fun observeRegistryDevices() {
        viewModelScope.launch {
            registry.devices.collect { devices ->
                _uiState.update { it.copy(devices = devices) }
            }
        }
    }

    private fun observeSavedCameras() {
        viewModelScope.launch {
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

    private fun emitMessage(text: String) {
        _effects.trySend(CamxUiEffect.ShowMessage(text))
    }

    companion object {
        private const val EXPIRY_TICK_MS = 1_000L

        private const val MSG_DISCOVERY_UNAVAILABLE =
            "Automatic discovery is unavailable on this network. Add the camera by IP."
        private const val MSG_INVALID_TOKEN =
            "API token must contain printable ASCII characters without spaces."
        private const val MSG_READ_CAMERAS_FAILED = "Could not load saved cameras."
        private const val MSG_SAVE_CAMERA_FAILED = "Could not save camera on this device."
        private const val MSG_FORGET_CAMERA_FAILED = "Could not remove saved camera."
        private const val MSG_READ_TOKEN_FAILED = "Could not read saved API token."
        private const val MSG_SAVE_TOKEN_FAILED = "Could not save API token on this device."
        private const val MSG_REMOVE_TOKEN_FAILED = "Could not remove saved API token."

        fun factory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext ?: context
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(CamxViewModel::class.java)) {
                        "Unsupported ViewModel class: ${modelClass.name}"
                    }
                    val origin = TimeSource.Monotonic.markNow()
                    val http = camxHttpClient()
                    return CamxViewModel(
                        tokenRepository = TokenStore(appContext),
                        savedCameras = SavedCameras(appContext),
                        beaconFlowProvider = { beaconDatagrams(appContext) },
                        transportFactory = { device, token -> CamxClient(http, device.baseUrl, token) },
                        clock = { origin.elapsedNow().inWholeMilliseconds },
                        processLifecycle = ProcessLifecycleOwner.get().lifecycle,
                        onClose = http::close,
                    ) as T
                }
            }
        }
    }
}
