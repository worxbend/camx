package dev.camx.remote

import dev.camx.remote.client.CamxClient
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.Reply
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Sends real requests through the production OkHttp client over local loopback sockets
 * and checks raw wire framing, redirect refusal, and no-retry semantics
 * against firmware/docs/api.md and firmware/include/camx/http.hpp.
 */
class WireFormatTest {
    private val token = "t".repeat(24)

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
        val redirectCases = listOf<Triple<Int, String, suspend (CamxClient) -> Reply>>(
            Triple(302, "Found") { it.readState() },
            Triple(302, "Found") { it.command("""{"op":"arm","epoch":1,"seq":1}""") },
            Triple(307, "Temporary Redirect") { it.command("""{"op":"arm","epoch":1,"seq":1}""") },
        )
        for ((status, reasonPhrase, send) in redirectCases) {
            val redirectTarget = newLoopbackServer()
            val redirectHits = AtomicInteger(0)
            val targetThread = thread(isDaemon = true) {
                try {
                    redirectTarget.accept().use { redirectHits.incrementAndGet() }
                } catch (_: SocketException) {
                    // Closing redirectTarget after the client returns aborts accept() without waiting.
                } catch (_: SocketTimeoutException) {
                    // Expected when no redirect request arrives before timeout.
                }
            }
            val reply = try {
                val location = "http://127.0.0.1:${redirectTarget.localPort}/steal"
                capture(
                    rawResponse = "HTTP/1.1 $status $reasonPhrase\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    send = send,
                ).second
            } finally {
                redirectTarget.close()
                targetThread.join(SERVER_SO_TIMEOUT_MS.toLong())
            }

            assertFalse(targetThread.isAlive, "Redirect target thread did not finish in time")
            val failed = assertIs<Reply.Failed>(reply)
            assertEquals(FailureKind.UnexpectedStatus, failed.kind)
            assertEquals("Unexpected reply (HTTP $status)", failed.reason)
            assertEquals(0, redirectHits.get(), "Bearer token must never be forwarded to a redirect target (HTTP $status)")
        }
    }

    @Test
    fun postDoesNotRetryWhenSocketClosesMidExchange() {
        val server = newLoopbackServer()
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
                // Wait for any illegal retry connection until the client returns and closes server.
                try {
                    server.accept().use {
                        connections.incrementAndGet()
                    }
                } catch (_: SocketException) {
                    // Closing server after the client returns aborts accept() without waiting.
                } catch (_: SocketTimeoutException) {
                    // Expected: OkHttp must not retry.
                }
            } catch (t: Throwable) {
                serverError.set(t)
            }
        }

        val reply = try {
            camxHttpClient().use { http ->
                runBlocking {
                    CamxClient(http, "http://127.0.0.1:${server.localPort}", token)
                        .command("""{"op":"arm","epoch":1,"seq":1}""")
                }
            }
        } finally {
            server.close()
            listener.join(SERVER_SO_TIMEOUT_MS.toLong())
        }
        assertFalse(listener.isAlive, "Server listener thread did not finish in time")
        serverError.get()?.let { throw AssertionError("Server thread failed", it) }

        val failed = assertIs<Reply.Failed>(reply)
        assertEquals(FailureKind.Network, failed.kind)
        assertEquals("Network error", failed.reason)
        assertEquals(1, connections.get(), "POST mutation must never be retried on connection drop")
    }

    @Test
    fun pooledConnectionDropNeverReplaysPostMutation() {
        // OkHttp only replays a request after a failure on a reused (pooled) connection. CamxClient always
        // sends `Connection: close`, so pool one with a raw keep-alive GET: this pins
        // retryOnConnectionFailure(false) itself, which postDoesNotRetryWhenSocketClosesMidExchange cannot.
        val server = newLoopbackServer()
        val mutationsReceived = AtomicInteger(0)
        val serverError = AtomicReference<Throwable?>(null)
        val listener = thread(isDaemon = true) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = SERVER_SO_TIMEOUT_MS
                    val input = socket.getInputStream()
                    readHttpRequest(input)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray(Charsets.ISO_8859_1))
                        flush()
                    }
                    // Read the POST on the pooled connection, then drop it without replying.
                    if (MUTATION_BODY in readHttpRequest(input)) mutationsReceived.incrementAndGet()
                }
                while (true) {
                    server.accept().use { socket ->
                        socket.soTimeout = SERVER_SO_TIMEOUT_MS
                        if (MUTATION_BODY in readHttpRequest(socket.getInputStream())) {
                            mutationsReceived.incrementAndGet()
                        }
                    }
                }
            } catch (_: SocketException) {
                // Closing server after the client returns aborts accept() without waiting.
            } catch (_: SocketTimeoutException) {
                // Expected when no replay connection arrives.
            } catch (t: Throwable) {
                serverError.set(t)
            }
        }

        try {
            camxHttpClient().use { http ->
                val url = "http://127.0.0.1:${server.localPort}/api/command"
                runBlocking { assertEquals("ok", http.get(url).bodyAsText()) }
                assertFails {
                    runBlocking {
                        http.post(url) { setBody(TextContent(MUTATION_BODY, ContentType.Application.Json)) }
                    }
                }
            }
        } finally {
            server.close()
            listener.join(SERVER_SO_TIMEOUT_MS.toLong())
        }
        assertFalse(listener.isAlive, "Server listener thread did not finish in time")
        serverError.get()?.let { throw AssertionError("Server thread failed", it) }
        assertEquals(1, mutationsReceived.get(), "POST mutation must never be replayed on a pooled connection")
    }

    @Test
    fun camxHttpClientBypassesSystemProxy() {
        camxHttpClient().use { http ->
            assertEquals(Proxy.NO_PROXY, http.engine.config.proxy, "Bearer token must never be sent to an HTTP proxy")
        }
    }

    private companion object {
        const val MUTATION_BODY = """{"op":"arm","epoch":1,"seq":1}"""
        const val SERVER_SO_TIMEOUT_MS = 5_000
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
