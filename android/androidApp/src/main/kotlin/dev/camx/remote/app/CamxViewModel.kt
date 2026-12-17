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
import dev.camx.remote.app.ui.toRemoteRouteState
import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.isValidApiToken
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.isValidPresetName
import dev.camx.remote.protocol.isValidPresetSlot
import dev.camx.remote.protocol.isValidSpeedScale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

sealed interface CamxUiEffect {
    data class ShowMessage(val text: String) : CamxUiEffect
}

class CamxViewModel internal constructor(
    private val tokenRepository: TokenRepository,
    private val savedCameras: SavedCameraRepository,
    beaconFlowProvider: () -> Flow<Datagram>,
    transportFactory: (FoundDevice, String) -> CamxTransport,
    clock: () -> Long,
    // Process-scoped ProcessLifecycleOwner lifecycle, never an Activity lifecycle.
    @Suppress("StaticFieldLeak")
    private val processLifecycle: Lifecycle,
    onClose: () -> Unit = {},
    cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
    defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    sessionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _tokenRequest = MutableStateFlow<FoundDevice?>(null)

    private val connectJob = SingleFlightJob()
    private val storageMutex = Mutex()
    private var connectingAttempt: ConnectingAttempt? = null
    private val connectingDeviceKey: String? get() = connectingAttempt?.deviceKey

    // Explicit capacity: Channel.BUFFERED with non-SUSPEND overflow shrinks to capacity 1 in kotlinx.coroutines.
    private val _effects = Channel<CamxUiEffect>(
        capacity = EFFECT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val effects: Flow<CamxUiEffect> = _effects.receiveAsFlow()

    private val discoveryController = CameraDiscoveryController(
        parentScope = viewModelScope,
        savedCameras = savedCameras,
        beaconFlowProvider = beaconFlowProvider,
        clock = clock,
        defaultDispatcher = defaultDispatcher,
        onStorageError = ::emitMessage,
    )

    private val sessionController = CameraSessionController(
        parentScope = viewModelScope,
        transportFactory = transportFactory,
        clock = clock,
        isForeground = { processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
        onClose = onClose,
        sessionDispatcher = sessionDispatcher,
        cleanupDispatcher = cleanupDispatcher,
    )

    val discoverUiState: StateFlow<DiscoverUiState>
        get() = discoveryController.uiState

    internal val activeSession: StateFlow<ActiveSession?>
        get() = sessionController.activeSession

    internal val remoteRouteState: StateFlow<RemoteRouteState?> = sessionController.activeSession
        .map { active -> active?.let { toRemoteRouteState(it.device, it.state) } }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeDevice: StateFlow<FoundDevice?> = remoteRouteState
        .map { it?.device }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val tokenRequest: StateFlow<FoundDevice?> = _tokenRequest.asStateFlow()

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
        observeSessionNotices()
        discoveryController.ensureSavedCamerasObserved()
    }

    internal fun onDiscoverAction(action: DiscoverAction) {
        when (action) {
            DiscoverAction.StartDiscovery -> startDiscovery()
            DiscoverAction.StopDiscovery -> stopDiscovery()
            is DiscoverAction.Connect -> discoveryController.findDevice(action.deviceKey)?.let(::connect)
            is DiscoverAction.Forget -> discoveryController.findDevice(action.deviceKey)?.let(::forget)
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
            RemoteAction.Stop -> stop()
            is RemoteAction.Jog -> jog(action.vector)
            is RemoteAction.Nudge -> nudge(action.vector)
            RemoteAction.Arm,
            RemoteAction.Disarm,
            is RemoteAction.SetReference,
            RemoteAction.Center,
            is RemoteAction.SetSpeed,
            is RemoteAction.RecallPreset,
            is RemoteAction.SavePreset,
            is RemoteAction.ClearPreset,
            -> action.toCommandOrNull()?.let(::send)
        }
    }

    internal fun startDiscovery() {
        discoveryController.start()
    }

    internal fun stopDiscovery() {
        discoveryController.stop()
    }

    /** Latest ACCESS_LOCAL_NETWORK grant state; only reported on API 37+, where it gates LAN traffic. */
    internal fun onLocalNetworkAccessChanged(granted: Boolean) {
        discoveryController.setLocalNetworkAccess(granted)
    }

    /** Returns false when the text is not an IPv4 address with optional port. */
    internal fun addManual(input: String): Boolean {
        val (host, port) = parseManualAddress(input) ?: return false
        addManualDevice(host, port)
        return true
    }

    private fun addManualDevice(host: String, port: Int) {
        val device = FoundDevice.manual(host, port)
        viewModelScope.launch {
            val saved = storageMutex.withLock {
                runStorageIo(MSG_SAVE_CAMERA_FAILED, fallback = false) {
                    savedCameras.add(host, port)
                    true
                }
            }
            if (saved) {
                discoveryController.ensureSavedCamerasObserved()
            }
        }
        connect(device)
    }

    /** Removes a camera added by IP from the list, with its stored token. */
    internal fun forget(device: FoundDevice) {
        if (!device.isManual) return
        if (_tokenRequest.value?.key == device.key) {
            _tokenRequest.value = null
        }
        if (connectingDeviceKey == device.key) {
            cancelConnect()
        }
        if (sessionController.activeSession.value?.device?.key == device.key) {
            disconnect()
        }
        viewModelScope.launch {
            val removed = storageMutex.withLock {
                val cameraRemoved = runStorageIo(MSG_FORGET_CAMERA_FAILED, fallback = false) {
                    savedCameras.remove(device.host, device.port)
                    true
                }
                if (cameraRemoved) {
                    runStorageIo(MSG_REMOVE_TOKEN_FAILED, fallback = Unit) {
                        tokenRepository.remove(device.tokenKey)
                    }
                }
                cameraRemoved
            }
            if (removed) {
                discoveryController.ensureSavedCamerasObserved()
            }
        }
    }

    internal fun connect(device: FoundDevice) {
        if (refuseWhileLocalNetworkBlocked()) return
        launchConnect(device) {
            val token = storageMutex.withLock {
                runStorageIo(MSG_READ_TOKEN_FAILED, fallback = null) {
                    tokenRepository.get(device.tokenKey)
                }
            }
            ensureActive()
            if (token == null || !isValidApiToken(token)) {
                _tokenRequest.value = device
            } else {
                open(device, token)
            }
        }
    }

    internal fun requestToken(device: FoundDevice) {
        _tokenRequest.value = device
    }

    internal fun dismissToken() {
        _tokenRequest.value = null
    }

    internal fun submitToken(device: FoundDevice, token: String) {
        cancelConnect()
        if (!isValidApiToken(token)) {
            emitMessage(MSG_INVALID_TOKEN)
            return
        }
        _tokenRequest.value = null
        launchConnect(device) {
            storageMutex.withLock {
                runStorageIo(MSG_SAVE_TOKEN_FAILED, fallback = Unit) {
                    // One trusted address per camera: drop its other address bindings and its id-only legacy entry.
                    if (!device.isManual) tokenRepository.removeAllForDevice(device.key)
                    tokenRepository.put(device.tokenKey, token)
                }
            }
            ensureActive()
            open(device, token)
        }
    }

    /** Leaving the remote screen: STOP if this phone could be moving the head. */
    internal fun disconnect() {
        cancelConnect()
        sessionController.disconnect()
    }

    internal fun send(command: Command) {
        sessionController.send(command)
    }

    internal fun stop() {
        sessionController.stop()
    }

    internal fun jog(vector: JogVector) {
        sessionController.jog(vector)
    }

    /** Short jog for accessibility actions, where dragging is not practical. */
    internal fun nudge(vector: JogVector) {
        sessionController.nudge(vector)
    }

    override fun onCleared() {
        processLifecycle.removeObserver(foregroundObserver)
        cancelConnect()
        discoveryController.clear()
        _effects.close()
        sessionController.clear()
    }

    private fun open(device: FoundDevice, token: String) {
        // A token submitted while blocked is still saved above; the session waits until access is allowed.
        if (refuseWhileLocalNetworkBlocked()) return
        stopDiscovery()
        sessionController.open(device, token)
    }

    /** Without LAN access every request would just time out as "offline"; say what is actually wrong instead. */
    private fun refuseWhileLocalNetworkBlocked(): Boolean {
        if (!discoveryController.isLocalNetworkBlocked) return false
        emitMessage(MSG_LOCAL_NETWORK_BLOCKED)
        return true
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

    private fun observeSessionNotices() {
        viewModelScope.launch {
            sessionController.notices.collect(::emitMessage)
        }
    }

    private suspend inline fun <T> runStorageIo(
        failureMessage: String,
        fallback: T,
        block: suspend () -> T,
    ): T = try {
        block()
    } catch (_: IOException) {
        emitMessage(failureMessage)
        fallback
    }

    private fun RemoteAction.toCommandOrNull(): Command? = when (this) {
        RemoteAction.Arm -> Command.Arm
        RemoteAction.Disarm -> Command.Disarm
        is RemoteAction.SetReference ->
            if (pan.isFinite() && tilt.isFinite()) Command.Reference(pan, tilt) else null
        RemoteAction.Center -> Command.Center
        is RemoteAction.SetSpeed -> if (isValidSpeedScale(speed)) Command.Motion(speed) else null
        is RemoteAction.RecallPreset -> if (isValidPresetSlot(slot)) Command.PresetMove(slot) else null
        is RemoteAction.SavePreset ->
            if (isValidPresetSlot(slot) && isValidPresetName(name)) Command.PresetSave(slot, name) else null
        is RemoteAction.ClearPreset -> if (isValidPresetSlot(slot)) Command.PresetClear(slot) else null
        RemoteAction.Disconnect,
        RemoteAction.RequestToken,
        RemoteAction.Stop,
        is RemoteAction.Jog,
        is RemoteAction.Nudge,
        -> null
    }

    private fun emitMessage(text: String) {
        _effects.trySend(CamxUiEffect.ShowMessage(text))
    }

    private class ConnectingAttempt(val deviceKey: String)

    private companion object {
        const val EFFECT_BUFFER_CAPACITY = 64

        const val MSG_INVALID_TOKEN =
            "API token must contain printable ASCII characters without spaces."
        const val MSG_SAVE_CAMERA_FAILED = "Could not save camera on this device."
        const val MSG_FORGET_CAMERA_FAILED = "Could not remove saved camera."
        const val MSG_READ_TOKEN_FAILED = "Could not read saved API token."
        const val MSG_SAVE_TOKEN_FAILED = "Could not save API token on this device."
        const val MSG_REMOVE_TOKEN_FAILED = "Could not remove saved API token."
    }
}
