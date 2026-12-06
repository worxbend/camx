package dev.camx.remote.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import dev.camx.remote.beaconDatagrams
import dev.camx.remote.camxHttpClient
import dev.camx.remote.client.CamxClient
import dev.camx.remote.discovery.DeviceRegistry
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.discovery.parseManualAddress
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.parseBeacon
import dev.camx.remote.session.CamxSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.time.TimeSource

/** A camera the remote screen is talking to. */
class Connection(val device: FoundDevice, val session: CamxSession)

class CamxViewModel(app: Application) : AndroidViewModel(app) {
    private val origin = TimeSource.Monotonic.markNow()
    fun now(): Long = origin.elapsedNow().inWholeMilliseconds

    private val registry = DeviceRegistry()
    val devices = registry.devices
    private val tokens = TokenStore(app)
    private val saved = SavedCameras(app)
    private val http = camxHttpClient()
    private var discovery: Job? = null

    var discoveryError by mutableStateOf<String?>(null)
        private set
    var connection by mutableStateOf<Connection?>(null)
        private set
    /** Device waiting for the user to type its API token. */
    var tokenRequest by mutableStateOf<FoundDevice?>(null)
        private set

    // Process-level, so a rotation does not count as leaving the app.
    private val foreground = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            connection?.session?.start()
        }

        override fun onStop(owner: LifecycleOwner) {
            connection?.session?.onBackground()
            stopDiscovery()
        }
    }

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(foreground)
        viewModelScope.launch {
            saved.all().forEach { (host, port) -> registry.addManual(host, port) }
        }
    }

    fun startDiscovery() {
        if (discovery?.isActive == true) return
        discoveryError = null
        discovery = viewModelScope.launch {
            launch {
                while (isActive) {
                    registry.expire(now())
                    delay(1_000)
                }
            }
            try {
                beaconDatagrams(getApplication()).collect { datagram ->
                    parseBeacon(datagram.payload, datagram.sourceHost)?.let { registry.onBeacon(it, now()) }
                }
            } catch (e: IOException) {
                discoveryError = "Automatic discovery is unavailable (${e.message}). Add the camera by IP."
            }
        }
    }

    fun stopDiscovery() {
        discovery?.cancel()
        discovery = null
    }

    /** Returns false when the text is not an IPv4 address with optional port. */
    fun addManual(input: String): Boolean {
        val (host, port) = parseManualAddress(input) ?: return false
        connect(registry.addManual(host, port))
        viewModelScope.launch { saved.add(host, port) }
        return true
    }

    /** Removes a camera added by IP from the list, with its stored token. */
    fun forget(device: FoundDevice) {
        if (!device.isManual) return
        registry.removeManual(device.key)
        viewModelScope.launch {
            saved.remove(device.host, device.port)
            tokens.remove(device.key)
        }
    }

    fun connect(device: FoundDevice) {
        viewModelScope.launch {
            val token = tokens.get(device.key)
            if (token == null) tokenRequest = device else open(device, token)
        }
    }

    fun requestToken(device: FoundDevice) {
        tokenRequest = device
    }

    fun dismissToken() {
        tokenRequest = null
    }

    fun submitToken(device: FoundDevice, token: String) {
        tokenRequest = null
        viewModelScope.launch {
            tokens.put(device.key, token)
            open(device, token)
        }
    }

    private fun open(device: FoundDevice, token: String) {
        connection?.session?.onBackground()
        val session = CamxSession(CamxClient(http, device.baseUrl, token), viewModelScope, ::now)
        connection = Connection(device, session)
        stopDiscovery()
        session.start()
    }

    /** Leaving the remote screen: STOP if this phone could be moving the head. */
    fun disconnect() {
        connection?.session?.onBackground()
        connection = null
    }

    fun send(command: Command) {
        val session = connection?.session ?: return
        viewModelScope.launch { session.send(command) }
    }

    fun stop() {
        connection?.session?.stop()
    }

    fun jog(vector: JogVector) {
        connection?.session?.setJog(vector)
    }

    /** Short jog for accessibility actions, where dragging is not practical. */
    fun nudge(vector: JogVector) {
        val session = connection?.session ?: return
        viewModelScope.launch {
            session.setJog(vector)
            delay(NUDGE_MS)
            session.setJog(JogVector.Zero)
        }
    }

    override fun onCleared() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(foreground)
        connection?.session?.close()
        http.close()
    }

    private companion object {
        const val NUDGE_MS = 700L
    }
}
