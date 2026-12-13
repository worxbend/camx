package dev.camx.remote

import android.content.Context
import android.net.wifi.WifiManager
import dev.camx.remote.client.camxDefaults
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.protocol.BEACON_MAX_BYTES
import dev.camx.remote.protocol.BEACON_PORT
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException

/** OkHttp must not silently retry a POST on a broken connection: mutations are never retried. */
fun camxHttpClient(): HttpClient = HttpClient(OkHttp) {
    camxDefaults()
    engine {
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
): Flow<Datagram> = flow {
    var lock: WifiManager.MulticastLock? = null
    var socket: DatagramSocket? = null
    try {
        lock = acquireLock()
        val udpSocket = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            soTimeout = 1_000
        }
        socket = udpSocket
        coroutineScope {
            // Unconfined cancellation closes the socket immediately so receive() wakes without waiting for soTimeout.
            val closer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    closeQuietly { udpSocket.close() }
                }
            }
            try {
                ensureActive()
                try {
                    udpSocket.bind(InetSocketAddress(port))
                } catch (e: SocketException) {
                    if (!isActive) return@coroutineScope
                    throw e
                }
                onBound(udpSocket.localPort)
                val buffer = ByteArray(BEACON_MAX_BYTES * 2) // room to see (and drop) oversize packets
                while (isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        udpSocket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (e: SocketException) {
                        if (!isActive) break
                        throw e
                    }
                    val host = (packet.address as? Inet4Address)?.hostAddress ?: continue
                    emit(Datagram(buffer.copyOf(packet.length), host))
                }
            } finally {
                closer.cancel()
            }
        }
    } finally {
        closeQuietly { socket?.close() }
        if (lock?.isHeld == true) closeQuietly { lock.release() }
    }
}.flowOn(ioDispatcher)

private inline fun closeQuietly(action: () -> Unit) {
    try {
        action()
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
