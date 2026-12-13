package dev.camx.remote

import dev.camx.remote.client.CamxClient
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.Reply
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.runBlocking
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Sends real requests through the production OkHttp client over local loopback sockets
 * and checks raw wire framing, redirect refusal, no-retry semantics, and reply mapping
 * against firmware/docs/api.md and firmware/include/camx/http.hpp.
 */
class WireFormatTest {
    private val token = "t".repeat(24)

    private fun validStateJson(result: String = "ok"): String =
        """{"api":1,"api_minor":1,"result":"$result","epoch":11,"seq":2,"armed":false,"referenced":true,"stopped":false,"moving":false,"axes":[{"degrees":0,"minimum":-170,"maximum":170},{"degrees":0,"minimum":-30,"maximum":50}]}"""

    private fun newLoopbackServer(): ServerSocket =
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).apply {
            soTimeout = SERVER_SO_TIMEOUT_MS
        }

    private fun readHttpRequest(input: InputStream): String {
        val headerBytes = ArrayList<Byte>(256)
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("Unexpected EOF while reading HTTP headers")
            headerBytes.add(b.toByte())
            val size = headerBytes.size
            if (size >= 4 &&
                headerBytes[size - 4] == CR &&
                headerBytes[size - 3] == LF &&
                headerBytes[size - 2] == CR &&
                headerBytes[size - 1] == LF
            ) {
                break
            }
        }
        val headerText = ByteArray(headerBytes.size) { headerBytes[it] }.toString(Charsets.ISO_8859_1)
        val length = headerText
            .substringBefore("\r\n\r\n")
            .split("\r\n")
            .drop(1)
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.toInt()
            ?: 0

        val bodyBytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(bodyBytes, offset, length - offset)
            if (read < 0) throw EOFException("Expected $length body bytes, got $offset")
            offset += read
        }
        return headerText + bodyBytes.toString(Charsets.UTF_8)
    }

    private fun capture(
        rawResponse: String = "HTTP/1.1 401 Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        send: suspend (CamxClient) -> Reply,
    ): Pair<String, Reply> {
        newLoopbackServer().use { server ->
            val rawRef = AtomicReference("")
            val serverError = AtomicReference<Throwable?>(null)
            val reader = thread(isDaemon = true) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = SERVER_SO_TIMEOUT_MS
                        rawRef.set(readHttpRequest(socket.getInputStream()))
                        socket.getOutputStream().write(rawResponse.toByteArray(Charsets.UTF_8))
                        socket.getOutputStream().flush()
                    }
                } catch (t: Throwable) {
                    serverError.set(t)
                }
            }
            val reply = camxHttpClient().use { http ->
                runBlocking {
                    send(CamxClient(http, "http://127.0.0.1:${server.localPort}", token))
                }
            }
            reader.join(SERVER_SO_TIMEOUT_MS.toLong())
            assertFalse(reader.isAlive, "Server thread did not finish in time")
            serverError.get()?.let { throw AssertionError("Server thread failed", it) }
            return rawRef.get() to reply
        }
    }

    private fun headers(raw: String): Map<String, String> =
        raw.substringBefore("\r\n\r\n")
            .split("\r\n")
            .drop(1)
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }

    @Test
    fun commandPostMatchesFirmwareParser() {
        val body = """{"op":"heartbeat","epoch":7,"seq":2}"""
        val (raw, reply) = capture { it.command(body) }
        val h = headers(raw)
        assertEquals(Reply.Unauthorized, reply)
        assertTrue(raw.startsWith("POST /api/command HTTP/1.1\r\n"), raw)
        assertEquals("application/json", h["content-type"])
        assertEquals(body.toByteArray(Charsets.UTF_8).size.toString(), h["content-length"])
        assertEquals("Bearer $token", h["authorization"])
        assertEquals("close", h["connection"]?.lowercase())
        assertTrue("host" in h && "transfer-encoding" !in h && "expect" !in h, raw)
        assertTrue(h.keys.all { key -> key.all { it in 'a'..'z' || it == '-' } }, raw)
        assertTrue(raw.substringBefore("\r\n\r\n").length + 4 < 1536, "headers over firmware limit")
        assertTrue(raw.endsWith(body), raw)
    }

    @Test
    fun stateGetHasNoBodyAndIncludesAuthAndConnectionClose() {
        val (raw, reply) = capture { it.readState() }
        val h = headers(raw)
        assertEquals(Reply.Unauthorized, reply)
        assertTrue(raw.startsWith("GET /api/state HTTP/1.1\r\n"), raw)
        assertEquals("Bearer $token", h["authorization"])
        assertEquals("close", h["connection"]?.lowercase())
        assertTrue("content-length" !in h || h["content-length"] == "0", raw)
    }

    @Test
    fun doesNotFollowHttp302RedirectsOrForwardBearerToken() {
        newLoopbackServer().use { redirectTarget ->
            val redirectHits = AtomicInteger(0)
            redirectTarget.soTimeout = 300
            val targetThread = thread(isDaemon = true) {
                try {
                    redirectTarget.accept().use { redirectHits.incrementAndGet() }
                } catch (_: SocketTimeoutException) {
                    // Expected: no redirect request should ever arrive.
                }
            }
            val location = "http://127.0.0.1:${redirectTarget.localPort}/steal"
            val (_, reply) = capture(
                rawResponse = "HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            ) { it.readState() }
            targetThread.join(SERVER_SO_TIMEOUT_MS.toLong())

            val failed = assertIs<Reply.Failed>(reply)
            assertEquals(FailureKind.UnexpectedStatus, failed.kind)
            assertEquals("Unexpected reply (HTTP 302)", failed.reason)
            assertEquals(0, redirectHits.get(), "Bearer token must never be forwarded to a redirect target")
        }
    }

    @Test
    fun postDoesNotRetryWhenSocketClosesMidExchange() {
        newLoopbackServer().use { server ->
            val connections = AtomicInteger(0)
            val serverError = AtomicReference<Throwable?>(null)
            val listener = thread(isDaemon = true) {
                try {
                    // First connection: read the POST and drop the socket without replying.
                    server.accept().use { socket ->
                        connections.incrementAndGet()
                        socket.soTimeout = SERVER_SO_TIMEOUT_MS
                        readHttpRequest(socket.getInputStream())
                    }
                    // Briefly watch for any illegal retry connection.
                    server.soTimeout = 250
                    try {
                        server.accept().use {
                            connections.incrementAndGet()
                        }
                    } catch (_: SocketTimeoutException) {
                        // Expected: OkHttp must not retry.
                    }
                } catch (t: Throwable) {
                    serverError.set(t)
                }
            }

            val reply = camxHttpClient().use { http ->
                runBlocking {
                    CamxClient(http, "http://127.0.0.1:${server.localPort}", token)
                        .command("""{"op":"arm","epoch":1,"seq":1}""")
                }
            }
            listener.join(SERVER_SO_TIMEOUT_MS.toLong())
            serverError.get()?.let { throw AssertionError("Server thread failed", it) }

            val failed = assertIs<Reply.Failed>(reply)
            assertEquals(FailureKind.Network, failed.kind)
            assertEquals("Network error", failed.reason)
            assertEquals(1, connections.get(), "POST mutation must never be retried on connection drop")
        }
    }

    @Test
    fun mapsRealHttpStatusesAndTimeoutsOverLoopback() {
        val okBody = validStateJson("ok")
        val (_, okReply) = capture(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${okBody.length}\r\nConnection: close\r\n\r\n$okBody",
        ) { it.readState() }
        val okState = assertIs<Reply.State>(okReply)
        assertEquals(200, okState.httpStatus)
        assertTrue(okState.accepted)

        val busyBody = validStateJson("busy")
        val (_, conflictReply) = capture(
            "HTTP/1.1 409 Conflict\r\nContent-Type: application/json\r\nContent-Length: ${busyBody.length}\r\nConnection: close\r\n\r\n$busyBody",
        ) { it.command("""{"op":"center","epoch":11,"seq":3}""") }
        val conflictState = assertIs<Reply.State>(conflictReply)
        assertEquals(409, conflictState.httpStatus)
        assertFalse(conflictState.accepted)

        val (_, errorReply) = capture(
            "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 4\r\nConnection: close\r\n\r\nfail",
        ) { it.readState() }
        val errorFailed = assertIs<Reply.Failed>(errorReply)
        assertEquals(FailureKind.UnexpectedStatus, errorFailed.kind)
        assertEquals("Unexpected reply (HTTP 500)", errorFailed.reason)

        newLoopbackServer().use { server ->
            val hold = thread(isDaemon = true) {
                try {
                    server.accept().use { Thread.sleep(2_000) }
                } catch (_: Exception) {
                    // Interrupted once the client times out.
                }
            }
            HttpClient(OkHttp) {
                expectSuccess = false
                followRedirects = false
                install(HttpTimeout) {
                    requestTimeoutMillis = 150
                    connectTimeoutMillis = 150
                    socketTimeoutMillis = 150
                }
            }.use { fastHttp ->
                val timeoutReply = runBlocking {
                    CamxClient(fastHttp, "http://127.0.0.1:${server.localPort}", token).readState()
                }
                assertEquals(Reply.Timeout, timeoutReply)
            }
            hold.interrupt()
            hold.join(SERVER_SO_TIMEOUT_MS.toLong())
        }
    }

    private companion object {
        const val SERVER_SO_TIMEOUT_MS = 5_000
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
