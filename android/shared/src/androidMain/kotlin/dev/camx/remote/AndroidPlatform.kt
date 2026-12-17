package dev.camx.remote

import android.content.Context
import android.net.wifi.WifiManager
import dev.camx.remote.client.camxDefaults
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.protocol.BEACON_MAX_BYTES
import dev.camx.remote.protocol.BEACON_PORT
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException

private const val SOCKET_SO_TIMEOUT_MS = 1_000

/**
 * OkHttp must not silently retry a POST on a broken connection: mutations are never retried.
 * The camera is always a direct LAN peer, so the system/Wi-Fi/VPN HTTP proxy is bypassed: a proxy would
 * receive the Bearer token in cleartext and could not reach a private camera address anyway.
 */
fun camxHttpClient(): HttpClient = HttpClient(OkHttp) {
    camxDefaults()
    engine {
        proxy = Proxy.NO_PROXY
        config {
            retryOnConnectionFailure(false)
        }
    }
}

/**
 * Receives discovery broadcasts on UDP [BEACON_PORT] while collected. Holds a Wi-Fi
 * MulticastLock (many phones drop broadcasts without it) and releases it on cancellation.
 */
@JvmOverloads
fun beaconDatagrams(
    context: Context,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Flow<Datagram> = udpBeaconDatagrams(
    port = BEACON_PORT,
    ioDispatcher = ioDispatcher,
    acquireLock = {
        val appContext = context.applicationContext ?: context
        val wifi: WifiManager? = appContext.getSystemService(WifiManager::class.java)
        acquireMulticastLock(wifi)
    },
)

internal fun udpBeaconDatagrams(
    port: Int,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    acquireLock: () -> WifiManager.MulticastLock? = { null },
    onBound: (Int) -> Unit = {},
    // Backstop wake-up for receive(); tests raise it so only the cancellation close can wake receive() in time.
    soTimeoutMs: Int = SOCKET_SO_TIMEOUT_MS,
): Flow<Datagram> = flow {
    currentCoroutineContext().ensureActive()
    val lock = acquireLock()
    var socket: DatagramSocket? = null
    try {
        val udpSocket = openBroadcastSocket(soTimeoutMs).also { socket = it }
        coroutineScope {
            // Close on ioDispatcher so receive() wakes promptly without blocking the cancelling thread (e.g. Main).
            val closer = launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    closeQuietly { udpSocket.close() }
                }
            }
            try {
                ensureActive()
                udpSocket.bind(InetSocketAddress(port))
                onBound(udpSocket.localPort)
                receiveBeaconLoop(udpSocket)
            } catch (e: SocketException) {
                if (isActive) throw e
            } finally {
                closer.cancel()
            }
        }
    } finally {
        closeQuietly { socket?.close() }
        if (lock?.isHeld == true) closeQuietly { lock.release() }
    }
}.flowOn(ioDispatcher)

private fun openBroadcastSocket(soTimeoutMs: Int): DatagramSocket = DatagramSocket(null).apply {
    reuseAddress = true
    broadcast = true
    soTimeout = soTimeoutMs
}

private suspend fun FlowCollector<Datagram>.receiveBeaconLoop(socket: DatagramSocket) {
    // Allocate 2x the protocol max so oversize packets arrive intact and are rejected instead of truncated.
    val buffer = ByteArray(BEACON_MAX_BYTES * 2)
    while (currentCoroutineContext().isActive) {
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            socket.receive(packet)
        } catch (_: SocketTimeoutException) {
            continue
        }
        val host = (packet.address as? Inet4Address)?.hostAddress ?: continue
        emit(Datagram(buffer.copyOf(packet.length), host))
    }
}

private fun closeQuietly(action: () -> Unit) {
    try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Cleanup must not mask the primary failure or skip releasing sibling resources.
    }
}

private fun acquireMulticastLock(wifi: WifiManager?): WifiManager.MulticastLock? {
    if (wifi == null) return null
    return try {
        wifi.createMulticastLock("camx-discovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    } catch (_: SecurityException) {
        null
    }
}
