package dev.camx.remote

import android.content.Context
import android.net.wifi.WifiManager
import dev.camx.remote.client.camxDefaults
import dev.camx.remote.discovery.Datagram
import dev.camx.remote.protocol.BEACON_MAX_BYTES
import dev.camx.remote.protocol.BEACON_PORT
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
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
fun beaconDatagrams(context: Context): Flow<Datagram> = flow {
    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    val lock = wifi.createMulticastLock("camx-discovery").apply {
        setReferenceCounted(false)
        acquire()
    }
    val socket = DatagramSocket(null).apply {
        reuseAddress = true
        broadcast = true
        soTimeout = 1_000 // wake up to notice cancellation
    }
    try {
        socket.bind(InetSocketAddress(BEACON_PORT))
        val buffer = ByteArray(BEACON_MAX_BYTES * 2) // room to see (and drop) oversize packets
        while (currentCoroutineContext().isActive) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val host = packet.address?.hostAddress ?: continue
            emit(Datagram(buffer.copyOf(packet.length), host))
        }
    } finally {
        socket.close()
        lock.release()
    }
}.flowOn(Dispatchers.IO)
