package dev.camx.remote

import dev.camx.remote.client.CamxClient
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Sends real requests through the production OkHttp client and checks the raw bytes against
 * the firmware's HTTP parser rules (firmware/include/camx/http.hpp), which reject a request
 * whose Content-Type is anything but exactly `application/json`.
 */
class WireFormatTest {
    private fun capture(send: suspend (CamxClient) -> Unit): String {
        ServerSocket(0).use { server ->
            var raw = ""
            val reader = thread {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val head = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    val length = head.firstOrNull { it.startsWith("Content-Length:", true) }
                        ?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val body = CharArray(length).also { input.read(it) }
                    raw = head.joinToString("\r\n") + "\r\n\r\n" + String(body)
                    socket.getOutputStream().write("HTTP/1.1 401 Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
            runBlocking { send(CamxClient(camxHttpClient(), "http://127.0.0.1:${server.localPort}", "t".repeat(24))) }
            reader.join(5_000)
            return raw
        }
    }

    private fun headers(raw: String) = raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }

    @Test
    fun commandPostMatchesFirmwareParser() {
        val body = """{"op":"heartbeat","epoch":7,"seq":2}"""
        val raw = capture { it.command(body) }
        val h = headers(raw)
        assertTrue(raw.startsWith("POST /api/command HTTP/1.1\r\n"), raw)
        assertEquals("application/json", h["content-type"])
        assertEquals(body.length.toString(), h["content-length"])
        assertEquals("Bearer " + "t".repeat(24), h["authorization"])
        assertTrue("host" in h && "transfer-encoding" !in h && "expect" !in h, raw)
        assertTrue(h.keys.all { key -> key.all { it in 'a'..'z' || it == '-' } }, raw)
        assertTrue(raw.substringBefore("\r\n\r\n").length + 4 < 1536, "headers over firmware limit")
        assertTrue(raw.endsWith(body), raw)
    }

    @Test
    fun stateGetHasNoBody() {
        val raw = capture { it.readState() }
        val h = headers(raw)
        assertTrue(raw.startsWith("GET /api/state HTTP/1.1\r\n"), raw)
        assertTrue("content-length" !in h || h["content-length"] == "0", raw)
    }
}
