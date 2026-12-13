package dev.camx.remote.app

import android.annotation.SuppressLint
import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.camx.remote.beaconDatagrams
import dev.camx.remote.camxHttpClient
import dev.camx.remote.client.CamxClient
import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.client.isValidApiToken
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.parseBeacon
import dev.camx.remote.session.CamxSession
import dev.camx.remote.session.SessionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    private val transportFactory: (FoundDevice, String) -> CamxTransport,
    private val clock: () -> Long,
    // Process-scoped ProcessLifecycleOwner lifecycle, never an Activity lifecycle.
    @SuppressLint("StaticFieldLeak")
    private val processLifecycle: Lifecycle,
    private val onClose: () -> Unit = {},
    private val cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val registry = DeviceRegistry()

    private val _uiState = MutableStateFlow(CamxUiState())
    val uiState: StateFlow<CamxUiState> = _uiState.asStateFlow()

    private val _effects = Channel<CamxUiEffect>(Channel.BUFFERED)
    val effects: Flow<CamxUiEffect> = _effects.receiveAsFlow()

    private var syncedManualKeys: Set<String> = emptySet()
    private var discoveryJob: Job? = null
    private var connectJob: Job? = null
    private var nudgeJob: Job? = null
    private var activeSession: CamxSession? = null
    private var sessionObserverJob: Job? = null
    private var sessionCommandJob: Job? = null

    // Process-level, so a rotation does not count as leaving the app.
    private val foregroundObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            val session = activeSession ?: return
            ensureCommandScope()
            session.start()
        }

        override fun onStop(owner: LifecycleOwner) {
            cancelConnect()
            cancelNudge()
            cancelCommandScope()
            activeSession?.onBackground()
            stopDiscovery()
        }
    }

    init {
        processLifecycle.addObserver(foregroundObserver)
        observeRegistryDevices()
        observeSavedCameras()
    }

    fun now(): Long = clock()

    fun startDiscovery() {
        if (discoveryJob?.isActive == true) return
        _uiState.update { it.copy(discoveryError = null) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            val expiryJob = launch {
                while (isActive) {
                    registry.expire(clock())
                    delay(EXPIRY_TICK_MS)
                }
            }
            try {
                beaconFlowProvider().collect { datagram ->
                    parseBeacon(datagram.payload, datagram.sourceHost)?.let { beacon ->
                        registry.onBeacon(beacon, clock())
                    }
                }
            } catch (_: IOException) {
                _uiState.update { it.copy(discoveryError = MSG_DISCOVERY_UNAVAILABLE) }
            } catch (_: SecurityException) {
                _uiState.update { it.copy(discoveryError = MSG_DISCOVERY_UNAVAILABLE) }
            } finally {
                expiryJob.cancel()
                if (discoveryJob === currentJob) {
                    discoveryJob = null
                }
            }
        }
        discoveryJob = job
        job.start()
    }

    fun stopDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
    }

    /** Returns false when the text is not an IPv4 address with optional port. */
    fun addManual(input: String): Boolean {
        val (host, port) = parseManualAddress(input) ?: return false
        val device = FoundDevice(
            key = "ip:$host:$port",
            name = host,
            host = host,
            port = port,
            firmware = "",
            lastSeenMs = null,
        )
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
        launchConnect {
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
        cancelConnect()
        if (!isValidApiToken(token)) {
            emitMessage(MSG_INVALID_TOKEN)
            return
        }
        _uiState.update { it.copy(tokenRequest = null) }
        launchConnect {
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
        cancelConnect()
        cancelNudge()
        cancelCommandScope()
        cancelSessionObservers()
        val session = activeSession
        activeSession = null
        session?.onBackground()
        _uiState.update { it.copy(activeDevice = null, sessionState = null) }
    }

    fun send(command: Command) {
        val session = activeSession ?: return
        val scope = activeCommandScope() ?: return
        scope.launch {
            session.send(command)
        }
    }

    fun stop() {
        cancelNudge()
        activeSession?.stop()
    }

    fun jog(vector: JogVector) {
        cancelNudge()
        activeSession?.setJog(vector)
    }

    /** Short jog for accessibility actions, where dragging is not practical. */
    fun nudge(vector: JogVector) {
        val session = activeSession ?: return
        val scope = activeCommandScope() ?: return
        cancelNudge()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            try {
                session.setJog(vector)
                delay(NUDGE_MS)
                session.setJog(JogVector.Zero)
            } finally {
                if (nudgeJob === currentJob) {
                    nudgeJob = null
                }
            }
        }
        nudgeJob = job
        job.start()
    }

    override fun onCleared() {
        processLifecycle.removeObserver(foregroundObserver)
        cancelConnect()
        cancelNudge()
        stopDiscovery()
        cancelCommandScope()
        cancelSessionObservers()
        val session = activeSession
        activeSession = null
        _effects.close()

        if (session != null && session.needsEmergencyStop()) {
            session.close()
            val cleanupScope = CoroutineScope(SupervisorJob() + cleanupDispatcher)
            cleanupScope.launch {
                try {
                    withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                        session.stopAndAwait()
                    }
                } finally {
                    try {
                        onClose()
                    } finally {
                        cleanupScope.cancel()
                    }
                }
            }
        } else {
            session?.close()
            onClose()
        }
    }

    private fun open(device: FoundDevice, token: String) {
        cancelNudge()
        cancelCommandScope()
        cancelSessionObservers()
        activeSession?.onBackground()

        val session = CamxSession(transportFactory(device, token), viewModelScope, clock)
        activeSession = session
        observeSession(session)
        _uiState.update { it.copy(activeDevice = device, sessionState = session.state.value) }
        stopDiscovery()

        if (processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            ensureCommandScope()
            session.start()
        }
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
                .collect(::reconcileManualDevices)
        }
    }

    private fun reconcileManualDevices(addresses: List<Pair<String, Int>>) {
        val desiredKeys = LinkedHashSet<String>(addresses.size)
        for ((host, port) in addresses) {
            desiredKeys.add(registry.addManual(host, port).key)
        }
        for (staleKey in syncedManualKeys - desiredKeys) {
            registry.removeManual(staleKey)
        }
        syncedManualKeys = desiredKeys
    }

    private fun observeSession(session: CamxSession) {
        val observerJob = SupervisorJob(viewModelScope.coroutineContext[Job])
        sessionObserverJob = observerJob
        val observerScope = CoroutineScope(viewModelScope.coroutineContext + observerJob)
        observerScope.launch {
            session.state.collect { state ->
                if (activeSession === session) {
                    _uiState.update { it.copy(sessionState = state) }
                }
            }
        }
        observerScope.launch {
            session.notices.collect { notice ->
                if (activeSession === session) {
                    emitMessage(notice.text)
                }
            }
        }
    }

    private fun launchConnect(block: suspend () -> Unit) {
        cancelConnect()
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            try {
                block()
            } finally {
                if (connectJob === currentJob) {
                    connectJob = null
                }
            }
        }
        connectJob = job
        job.start()
    }

    private fun cancelConnect() {
        connectJob?.cancel()
        connectJob = null
    }

    private fun cancelNudge() {
        nudgeJob?.cancel()
        nudgeJob = null
    }

    private fun ensureCommandScope(): CoroutineScope {
        val existing = sessionCommandJob
        val commandJob = if (existing != null && existing.isActive) {
            existing
        } else {
            SupervisorJob(viewModelScope.coroutineContext[Job]).also { sessionCommandJob = it }
        }
        return CoroutineScope(viewModelScope.coroutineContext + commandJob)
    }

    private fun activeCommandScope(): CoroutineScope? {
        val commandJob = sessionCommandJob?.takeIf(Job::isActive) ?: return null
        return CoroutineScope(viewModelScope.coroutineContext + commandJob)
    }

    private fun cancelCommandScope() {
        sessionCommandJob?.cancel()
        sessionCommandJob = null
    }

    private fun cancelSessionObservers() {
        sessionObserverJob?.cancel()
        sessionObserverJob = null
    }

    private fun emitMessage(text: String) {
        _effects.trySend(CamxUiEffect.ShowMessage(text))
    }

    companion object {
        private const val NUDGE_MS = 700L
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
