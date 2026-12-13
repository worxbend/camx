package dev.camx.remote

import dev.camx.remote.client.CamxClient
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.MAX_RESPONSE_BYTES
import dev.camx.remote.client.Reply
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class CamxClientHostTest {
    private fun validStateJson(result: String = "ok"): String =
        """{"api":1,"api_minor":1,"result":"$result","epoch":42,"seq":3,"armed":false,"referenced":true,"stopped":false,"moving":false,"axes":[{"degrees":0,"minimum":-170,"maximum":170},{"degrees":0,"minimum":-30,"maximum":50}]}"""

    private fun withHttpClient(block: suspend (HttpClient) -> Unit) = runBlocking {
        val http = camxHttpClient()
        try {
            block(http)
        } finally {
            http.close()
        }
    }

    private fun serveOnce(rawResponse: String, requestLineOut: AtomicReference<String>? = null): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0)
        val worker = thread(isDaemon = true) {
            try {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val firstLine = reader.readLine()
                    requestLineOut?.set(firstLine)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    socket.getOutputStream().write(rawResponse.toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                }
            } catch (_: Exception) {
                // Socket may close early when the client rejects an unexpected/oversized response.
            }
        }
        return server to worker
    }

    @Test
    fun rejectsInvalidTokensWithoutOpeningNetworkConnection() = withHttpClient { http ->
        ServerSocket(0).use { server ->
            val connected = AtomicBoolean(false)
            val acceptor = thread(isDaemon = true) {
                try {
                    server.soTimeout = 300
                    server.accept().use { connected.set(true) }
                } catch (_: Exception) {
                    // Expected timeout when no client connects.
                }
            }
            val invalidTokens = listOf("", "has space", "bad\r\nX-Test: 1", "x".repeat(513))
            for (token in invalidTokens) {
                val client = CamxClient(http, "http://127.0.0.1:${server.localPort}", token)
                assertEquals(Reply.Unauthorized, client.readState())
                assertEquals(Reply.Unauthorized, client.command("""{"op":"stop"}"""))
            }
            acceptor.join(1_000)
            assertFalse(connected.get(), "invalid tokens must not touch the network")
        }
    }

    @Test
    fun normalizesTrailingBaseUrlSlashes() = withHttpClient { http ->
        val body = validStateJson()
        val requestLine = AtomicReference<String>()
        val (server, worker) = serveOnce(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body",
            requestLine,
        )
        server.use {
            val client = CamxClient(http, "http://127.0.0.1:${server.localPort}///", "valid-token")
            val reply = assertIs<Reply.State>(client.readState())
            assertTrue(reply.accepted)
            worker.join(2_000)
            assertEquals("GET /api/state HTTP/1.1", requestLine.get())
        }
    }

    @Test
    fun dispatchesStatusCodesAndRejectsMalformedOrOversizedBodies() = withHttpClient { http ->
        // 409 conflict with full state body
        val busyBody = validStateJson("busy")
        serveOnce("HTTP/1.1 409 Conflict\r\nContent-Length: ${busyBody.length}\r\nConnection: close\r\n\r\n$busyBody").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.State>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals(409, reply.httpStatus)
                assertFalse(reply.accepted)
            }
            t.join(2_000)
        }

        // 200 with invalid JSON payload -> InvalidPayload
        serveOnce("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nnotjson").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals("Unexpected reply (HTTP 200)", reply.reason)
                assertEquals(FailureKind.InvalidPayload, reply.kind)
            }
            t.join(2_000)
        }

        // 200 at exact 32 KiB limit -> accepted
        val base = validStateJson()
        val exactLimitBody = base + " ".repeat(MAX_RESPONSE_BYTES - base.length)
        assertEquals(MAX_RESPONSE_BYTES, exactLimitBody.length)
        serveOnce("HTTP/1.1 200 OK\r\nContent-Length: ${exactLimitBody.length}\r\nConnection: close\r\n\r\n$exactLimitBody").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.State>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertTrue(reply.accepted)
            }
            t.join(2_000)
        }

        // 200 over 32 KiB limit with Content-Length -> Response too large
        val overLimitBody = exactLimitBody + " "
        serveOnce("HTTP/1.1 200 OK\r\nContent-Length: ${overLimitBody.length}\r\nConnection: close\r\n\r\n$overLimitBody").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals("Response too large", reply.reason)
                assertEquals(FailureKind.InvalidPayload, reply.kind)
            }
            t.join(2_000)
        }

        // 200 over 32 KiB limit without Content-Length (close-delimited) -> Response too large
        serveOnce("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n$overLimitBody").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals("Response too large", reply.reason)
                assertEquals(FailureKind.InvalidPayload, reply.kind)
            }
            t.join(2_000)
        }

        // 500 with large body -> UnexpectedStatus without buffering arbitrary body
        val hugeBody = "x".repeat(MAX_RESPONSE_BYTES * 2)
        serveOnce("HTTP/1.1 500 Error\r\nContent-Length: ${hugeBody.length}\r\nConnection: close\r\n\r\n$hugeBody").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals("Unexpected reply (HTTP 500)", reply.reason)
                assertEquals(FailureKind.UnexpectedStatus, reply.kind)
            }
            t.join(2_000)
        }
    }

    @Test
    fun sanitizesNetworkErrorsAndNeverLeaksTokens() = withHttpClient { http ->
        val closedPort = ServerSocket(0).use { it.localPort }
        val secretToken = "super-secret-camx-token-999"
        val client = CamxClient(http, "http://127.0.0.1:$closedPort", secretToken)
        val reply = assertIs<Reply.Failed>(client.readState())
        assertEquals("Network error", reply.reason)
        assertEquals(FailureKind.Network, reply.kind)
        assertFalse(reply.reason.contains(secretToken))
    }

    @Test
    fun mapsTimeoutsAndPropagatesCancellation(): Unit = runBlocking {
        ServerSocket(0).use { server ->
            val hold = thread(isDaemon = true) {
                try {
                    server.accept().use { Thread.sleep(2_000) }
                } catch (_: Exception) {
                    // Interrupted once the timeout test completes.
                }
            }
            val fastTimeoutHttp = HttpClient(OkHttp) {
                expectSuccess = false
                followRedirects = false
                install(HttpTimeout) {
                    requestTimeoutMillis = 150
                    connectTimeoutMillis = 150
                    socketTimeoutMillis = 150
                }
            }
            try {
                val client = CamxClient(fastTimeoutHttp, "http://127.0.0.1:${server.localPort}", "valid-token")
                assertEquals(Reply.Timeout, client.readState())
            } finally {
                fastTimeoutHttp.close()
                hold.interrupt()
            }
        }

        ServerSocket(0).use { server ->
            val hold = thread(isDaemon = true) {
                try {
                    server.accept().use { Thread.sleep(2_000) }
                } catch (_: Exception) {
                    // Interrupted once the cancellation test completes.
                }
            }
            val http = camxHttpClient()
            try {
                val client = CamxClient(http, "http://127.0.0.1:${server.localPort}", "valid-token")
                val job = async(Dispatchers.IO) { client.readState() }
                delay(50)
                job.cancel()
                assertFailsWith<CancellationException> { job.await() }
            } finally {
                http.close()
                hold.interrupt()
            }
        }
    }

    @Test
    fun udpBeaconDatagramsReceivesIpv4AndCancelsImmediately(): Unit = runBlocking {
        val port = DatagramSocket(0).use { it.localPort }
        val received = async(Dispatchers.IO) {
            udpBeaconDatagrams(port = port, ioDispatcher = Dispatchers.IO).first()
        }
        delay(50)
        val payload = """{"camx":1}""".toByteArray()
        DatagramSocket().use { sender ->
            sender.send(DatagramPacket(payload, payload.size, InetAddress.getByName("127.0.0.1"), port))
        }
        val datagram = received.await()
        assertEquals("127.0.0.1", datagram.sourceHost)
        assertEquals("""{"camx":1}""", datagram.payload.decodeToString())

        // Cancellation must wake socket.receive() promptly rather than waiting for the 1 s soTimeout.
        val cancelPort = DatagramSocket(0).use { it.localPort }
        val collector = launch(Dispatchers.IO) {
            udpBeaconDatagrams(port = cancelPort, ioDispatcher = Dispatchers.IO).collect { }
        }
        delay(80)
        val start = TimeSource.Monotonic.markNow()
        collector.cancelAndJoin()
        val elapsedMs = start.elapsedNow().inWholeMilliseconds
        assertTrue(elapsedMs < 500, "cancellation took ${elapsedMs}ms (expected immediate wakeup)")
    }

    @Test
    fun udpBeaconDatagramsPropagatesActiveBindFailure(): Unit = runBlocking {
        // Holding an exclusive socket without reuseAddress triggers BindException on the same port.
        DatagramSocket(0).use { occupied ->
            assertFailsWith<IOException> {
                udpBeaconDatagrams(port = occupied.localPort, ioDispatcher = Dispatchers.IO).collect { }
            }
        }
    }
}
