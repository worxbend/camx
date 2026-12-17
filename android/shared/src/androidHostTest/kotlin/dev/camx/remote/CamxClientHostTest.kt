package dev.camx.remote

import dev.camx.remote.client.CamxClient
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.MAX_COMMAND_BYTES
import dev.camx.remote.client.MAX_RESPONSE_BYTES
import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.BEACON_MAX_BYTES
import dev.camx.remote.protocol.parseBeacon
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Upper bound for a cancelled beacon flow to finish once its socket is closed. */
private const val JOIN_DEADLINE_MS = 5_000L

/** Longer than [JOIN_DEADLINE_MS]: a regression where only the socket timeout wakes receive() fails the join. */
private const val SO_TIMEOUT_PAST_JOIN_DEADLINE_MS = 10_000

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
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).apply {
            soTimeout = 5_000
        }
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
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
        val connected = AtomicBoolean(false)
        val acceptor = thread(isDaemon = true) {
            try {
                server.accept().use { connected.set(true) }
            } catch (_: SocketException) {
                // Closing server after client calls return aborts accept() immediately.
            } catch (_: SocketTimeoutException) {
                // Expected when no client connects before timeout.
            }
        }
        try {
            val invalidTokens = listOf("", "has space", "bad\r\nX-Test: 1", "x".repeat(513))
            for (token in invalidTokens) {
                val client = CamxClient(http, "http://127.0.0.1:${server.localPort}", token)
                assertEquals(Reply.Unauthorized, client.readState())
                assertEquals(Reply.Unauthorized, client.command("""{"op":"stop"}"""))
            }
        } finally {
            server.close()
            acceptor.join(2_000)
        }
        assertFalse(acceptor.isAlive, "Acceptor thread did not finish in time")
        assertFalse(connected.get(), "invalid tokens must not touch the network")
    }

    @Test
    fun rejectsInvalidCommandBodiesWithoutOpeningNetworkConnection() = withHttpClient { http ->
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
        val connected = AtomicBoolean(false)
        val acceptor = thread(isDaemon = true) {
            try {
                server.accept().use { connected.set(true) }
            } catch (_: SocketException) {
                // Closing server after client calls return aborts accept() immediately.
            } catch (_: SocketTimeoutException) {
                // Expected when no client connects before timeout.
            }
        }
        try {
            val client = CamxClient(http, "http://127.0.0.1:${server.localPort}", "valid-token")
            val invalidBodies = listOf(
                "",
                "a".repeat(MAX_COMMAND_BYTES + 1),
                // Fewer than 768 UTF-16 code units, but > 768 UTF-8 bytes.
                "é".repeat(MAX_COMMAND_BYTES / 2 + 1),
                "{\"op\":\"stop\u0000\"}",
            )
            for (body in invalidBodies) {
                val reply = assertIs<Reply.Failed>(client.command(body))
                assertEquals(FailureKind.InvalidRequest, reply.kind)
                assertEquals("Invalid command payload", reply.reason)
            }
        } finally {
            server.close()
            acceptor.join(2_000)
        }
        assertFalse(acceptor.isAlive, "Acceptor thread did not finish in time")
        assertFalse(connected.get(), "invalid command payloads must not touch the network")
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
        // 400 bad request with full state body
        val rangeBody = validStateJson("range")
        serveOnce("HTTP/1.1 400 Bad Request\r\nContent-Length: ${rangeBody.length}\r\nConnection: close\r\n\r\n$rangeBody").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.State>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals(400, reply.httpStatus)
                assertFalse(reply.accepted)
                assertEquals("range", reply.state.result)
            }
            t.join(2_000)
        }

        // 400 bad request with bare error JSON -> InvalidPayload
        val bareErrorBody = """{"error":"invalid"}"""
        serveOnce("HTTP/1.1 400 Bad Request\r\nContent-Length: ${bareErrorBody.length}\r\nConnection: close\r\n\r\n$bareErrorBody").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals("Unexpected reply (HTTP 400)", reply.reason)
                assertEquals(FailureKind.InvalidPayload, reply.kind)
            }
            t.join(2_000)
        }

        // 404 not found -> UnexpectedStatus
        serveOnce("HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\nConnection: close\r\n\r\nnot found").let { (s, t) ->
            s.use {
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${s.localPort}", "tok").readState())
                assertEquals("Unexpected reply (HTTP 404)", reply.reason)
                assertEquals(FailureKind.UnexpectedStatus, reply.kind)
            }
            t.join(2_000)
        }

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

        // 200 at exact 32 KiB limit with Content-Length -> accepted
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

        // 200 at exact 32 KiB limit without Content-Length (close-delimited) -> accepted
        serveOnce("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n$exactLimitBody").let { (s, t) ->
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
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 5_000
            val release = CountDownLatch(1)
            val hold = thread(isDaemon = true) {
                try {
                    server.accept().use { release.await(5, TimeUnit.SECONDS) }
                } catch (_: Exception) {
                    // Unblocked once the timeout test finishes.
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
                assertEquals(Reply.Timeout, withTimeout(5_000) { client.readState() })
            } finally {
                release.countDown()
                fastTimeoutHttp.close()
                hold.interrupt()
                hold.join(2_000)
            }
        }

        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 5_000
            val accepted = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val hold = thread(isDaemon = true) {
                try {
                    server.accept().use {
                        accepted.complete(Unit)
                        release.await(5, TimeUnit.SECONDS)
                    }
                } catch (_: Exception) {
                    // Unblocked once the cancellation test finishes.
                }
            }
            val http = camxHttpClient()
            try {
                val client = CamxClient(http, "http://127.0.0.1:${server.localPort}", "valid-token")
                val job = async(Dispatchers.IO) { client.readState() }
                withTimeout(5_000) { accepted.await() }
                job.cancel()
                withTimeout(5_000) {
                    assertFailsWith<CancellationException> { job.await() }
                }
            } finally {
                release.countDown()
                http.close()
                hold.interrupt()
                hold.join(2_000)
            }
        }
    }

    @Test
    fun udpBeaconDatagramsReceivesIpv4AndCancelsImmediately(): Unit = runBlocking {
        val boundPort = CompletableDeferred<Int>()
        val received = async(Dispatchers.IO) {
            udpBeaconDatagrams(
                port = 0,
                ioDispatcher = Dispatchers.IO,
                onBound = { boundPort.complete(it) },
            ).first()
        }
        val port = withTimeout(5_000) { boundPort.await() }
        val payload = """{"camx":1}""".toByteArray()
        DatagramSocket().use { sender ->
            sender.send(DatagramPacket(payload, payload.size, InetAddress.getLoopbackAddress(), port))
        }
        val datagram = withTimeout(5_000) { received.await() }
        assertEquals("127.0.0.1", datagram.sourceHost)
        assertEquals("""{"camx":1}""", datagram.payload.decodeToString())

        // Cancellation must wake socket.receive() by closing the socket: the soTimeout backstop is set past the
        // join deadline, so a missing close fails here deterministically instead of racing a wall-clock bound.
        val cancelBound = CompletableDeferred<Int>()
        val collector = launch(Dispatchers.IO) {
            udpBeaconDatagrams(
                port = 0,
                ioDispatcher = Dispatchers.IO,
                onBound = { cancelBound.complete(it) },
                soTimeoutMs = SO_TIMEOUT_PAST_JOIN_DEADLINE_MS,
            ).collect { }
        }
        withTimeout(5_000) { cancelBound.await() }
        withTimeout(JOIN_DEADLINE_MS) { collector.cancelAndJoin() }
    }

    @Test
    fun udpBeaconDatagramsEmitsOversizePayloadWithoutTruncation(): Unit = runBlocking {
        val boundPort = CompletableDeferred<Int>()
        val received = async(Dispatchers.IO) {
            udpBeaconDatagrams(
                port = 0,
                ioDispatcher = Dispatchers.IO,
                onBound = { boundPort.complete(it) },
            ).first()
        }
        val port = withTimeout(5_000) { boundPort.await() }
        val oversizePayload = ByteArray(BEACON_MAX_BYTES + 32) { 'x'.code.toByte() }
        DatagramSocket().use { sender ->
            sender.send(
                DatagramPacket(
                    oversizePayload,
                    oversizePayload.size,
                    InetAddress.getLoopbackAddress(),
                    port,
                ),
            )
        }
        val datagram = withTimeout(5_000) { received.await() }
        assertEquals("127.0.0.1", datagram.sourceHost)
        assertEquals(oversizePayload.size, datagram.payload.size)
        assertTrue(oversizePayload.contentEquals(datagram.payload))
        assertNull(parseBeacon(datagram.payload, datagram.sourceHost))
    }

    @Test
    fun udpBeaconDatagramsIsolatesSequentialDecreasingSizePackets(): Unit = runBlocking {
        val boundPort = CompletableDeferred<Int>()
        val firstReceived = CompletableDeferred<Unit>()
        val firstPayload = ByteArray(180) { index -> ('A'.code + (index % 26)).toByte() }
        val secondPayload = ByteArray(20) { index -> ('0'.code + (index % 10)).toByte() }

        val received = async(Dispatchers.IO) {
            udpBeaconDatagrams(
                port = 0,
                ioDispatcher = Dispatchers.IO,
                onBound = { boundPort.complete(it) },
            )
                .onEach { firstReceived.complete(Unit) }
                .take(2)
                .toList()
        }
        try {
            val port = withTimeout(5_000) { boundPort.await() }
            val loopback = InetAddress.getLoopbackAddress()
            DatagramSocket().use { sender ->
                sender.send(DatagramPacket(firstPayload, firstPayload.size, loopback, port))
                // Wait until the first datagram is collected before reusing the receiver buffer for the shorter packet.
                withTimeout(5_000) { firstReceived.await() }
                sender.send(DatagramPacket(secondPayload, secondPayload.size, loopback, port))
            }

            val datagrams = withTimeout(5_000) { received.await() }
            assertEquals(2, datagrams.size)
            assertEquals("127.0.0.1", datagrams[0].sourceHost)
            assertEquals(firstPayload.size, datagrams[0].payload.size)
            assertTrue(firstPayload.contentEquals(datagrams[0].payload))
            assertEquals("127.0.0.1", datagrams[1].sourceHost)
            assertEquals(secondPayload.size, datagrams[1].payload.size)
            assertTrue(secondPayload.contentEquals(datagrams[1].payload))
            assertFalse(datagrams[0].payload === datagrams[1].payload)
        } finally {
            received.cancel()
        }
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

    @Test
    fun udpBeaconDatagramsCancelsPromptlyFromDistinctThreadOffCancellingThread(): Unit = runBlocking {
        val bound = CompletableDeferred<Int>()
        val trackCloseDispatch = AtomicBoolean(false)
        val closeDispatched = CompletableDeferred<Unit>()
        val releaseClose = CountDownLatch(1)
        val closeThread = AtomicReference<Thread?>(null)
        val trackingIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (trackCloseDispatch.get()) {
                    Dispatchers.IO.dispatch(context) {
                        closeDispatched.complete(Unit)
                        releaseClose.await(5, TimeUnit.SECONDS)
                        closeThread.compareAndSet(null, Thread.currentThread())
                        block.run()
                    }
                } else {
                    Dispatchers.IO.dispatch(context, block)
                }
            }
        }

        val collector = launch(Dispatchers.Default) {
            udpBeaconDatagrams(
                port = 0,
                ioDispatcher = trackingIo,
                onBound = { bound.complete(it) },
                soTimeoutMs = SO_TIMEOUT_PAST_JOIN_DEADLINE_MS,
            ).collect { }
        }
        try {
            withTimeout(5_000) { bound.await() }
            trackCloseDispatch.set(true)

            val cancelCompleted = CompletableDeferred<Unit>()
            val cancellerThread = thread(isDaemon = true, name = "test-main-canceller") {
                collector.cancel()
                cancelCompleted.complete(Unit)
            }
            try {
                // Cancelling from another thread must return immediately without closing the socket inline.
                withTimeout(5_000) { cancelCompleted.await() }
                withTimeout(5_000) { closeDispatched.await() }

                // Only the held close can wake receive(): the flow stays blocked until it is released.
                assertFalse(collector.isCompleted, "receive() woke before the socket was closed")
                releaseClose.countDown()
                withTimeout(JOIN_DEADLINE_MS) { collector.join() }

                val worker = closeThread.get()
                assertTrue(
                    worker != null && worker != cancellerThread,
                    "DatagramSocket close ran on $worker instead of ioDispatcher",
                )
            } finally {
                releaseClose.countDown()
                cancellerThread.join(2_000)
            }
        } finally {
            releaseClose.countDown()
            collector.cancelAndJoin()
        }
    }

    @Test
    fun udpBeaconDatagramsDoesNotAcquireLockWhenCancelledBeforeStart(): Unit = runBlocking {
        val lockAcquired = AtomicBoolean(false)
        val cancelledJob = Job().apply { cancel() }
        assertFailsWith<CancellationException> {
            withContext(cancelledJob) {
                udpBeaconDatagrams(
                    port = 0,
                    ioDispatcher = Dispatchers.IO,
                    acquireLock = {
                        lockAcquired.set(true)
                        null
                    },
                ).collect { }
            }
        }
        assertFalse(lockAcquired.get(), "cancelled collector must never acquire MulticastLock")
    }

    @Test
    fun truncatedContentLengthBodyMapsToNetworkFailure() = withHttpClient { http ->
        val partialBody = """{"api":1,"result":"ok"""
        val (server, worker) = serveOnce(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 500\r\nConnection: close\r\n\r\n$partialBody",
        )
        try {
            val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${server.localPort}", "tok").readState())
            assertEquals(FailureKind.Network, reply.kind)
            assertEquals("Network error", reply.reason)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun midBodyStallAfter200HeadersMapsToTimeout(): Unit = runBlocking {
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 5_000
            val release = CountDownLatch(1)
            val hold = thread(isDaemon = true) {
                try {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val partial = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 500\r\nConnection: close\r\n\r\n{\"api\":1"
                        socket.getOutputStream().write(partial.toByteArray(Charsets.UTF_8))
                        socket.getOutputStream().flush()
                        release.await(5, TimeUnit.SECONDS)
                    }
                } catch (_: Exception) {
                    // Socket closes once the client times out or the test cleans up.
                }
            }
            val fastTimeoutHttp = HttpClient(OkHttp) {
                expectSuccess = false
                followRedirects = false
                install(HttpTimeout) {
                    requestTimeoutMillis = 2_000
                    connectTimeoutMillis = 500
                    socketTimeoutMillis = 150
                }
            }
            try {
                val client = CamxClient(fastTimeoutHttp, "http://127.0.0.1:${server.localPort}", "valid-token")
                assertEquals(Reply.Timeout, withTimeout(5_000) { client.readState() })
            } finally {
                release.countDown()
                fastTimeoutHttp.close()
                hold.interrupt()
                hold.join(2_000)
            }
        }
    }

    @Test
    fun chunkedResponseExceedingMaxBytesMapsToResponseTooLarge() = withHttpClient { http ->
        val firstChunk = validStateJson()
        val spacerChunk = " ".repeat(8 * 1024)
        val chunkedPayload = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/json\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Connection: close\r\n\r\n")
            append(firstChunk.length.toString(16)).append("\r\n").append(firstChunk).append("\r\n")
            repeat(5) {
                append(spacerChunk.length.toString(16)).append("\r\n").append(spacerChunk).append("\r\n")
            }
            append("0\r\n\r\n")
        }
        val (server, worker) = serveOnce(chunkedPayload)
        try {
            val reply = assertIs<Reply.Failed>(CamxClient(http, "http://127.0.0.1:${server.localPort}", "tok").readState())
            assertEquals(FailureKind.InvalidPayload, reply.kind)
            assertEquals("Response too large", reply.reason)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }
}
