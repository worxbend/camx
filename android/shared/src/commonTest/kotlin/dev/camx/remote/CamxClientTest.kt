package dev.camx.remote

import dev.camx.remote.client.API_TOKEN_MAX_BYTES
import dev.camx.remote.client.CamxClient
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.MAX_COMMAND_BYTES
import dev.camx.remote.client.MAX_RESPONSE_BYTES
import dev.camx.remote.client.Reply
import dev.camx.remote.client.camxDefaults
import dev.camx.remote.protocol.FirmwareCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CamxClientTest {
    private val validToken = "camx_secret_token_42"

    private fun validStateJson(result: String = "ok"): String =
        """{"api":1,"api_minor":1,"result":"$result","epoch":42,"seq":3,"armed":false,"referenced":true,"stopped":false,"moving":false,"axes":[{"degrees":0,"minimum":-170,"maximum":170},{"degrees":0,"minimum":-30,"maximum":50}]}"""

    private fun paddedStateJsonBytes(targetSize: Int): ByteArray {
        val base = validStateJson()
        val padded = base + " ".repeat(targetSize - base.length)
        return padded.encodeToByteArray().also { assertEquals(targetSize, it.size) }
    }

    private suspend fun CoroutineScope.cancelledPrefixResponse(
        request: HttpRequestData,
        prefixBytes: ByteArray,
        cause: Throwable,
        declaredContentLength: Long? = null,
    ): HttpResponseData {
        val channel = ByteChannel(autoFlush = true)
        channel.writeFully(prefixBytes)
        launch {
            yield()
            channel.cancel(cause)
        }
        val headers = HeadersBuilder().apply {
            append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            if (declaredContentLength != null) {
                append(HttpHeaders.ContentLength, declaredContentLength.toString())
            }
        }.build()
        return HttpResponseData(
            statusCode = HttpStatusCode.OK,
            requestTime = GMTDate.START,
            headers = headers,
            version = HttpProtocolVersion.HTTP_1_1,
            body = channel,
            callContext = request.executionContext,
        )
    }

    private fun responseOf(
        status: HttpStatusCode,
        body: String = "",
        includeContentLength: Boolean = true,
        extraHeaders: Map<String, String> = emptyMap(),
    ): (HttpRequestData) -> HttpResponseData = { request ->
        val bytes = body.encodeToByteArray()
        val headers = HeadersBuilder().apply {
            append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            if (includeContentLength) {
                append(HttpHeaders.ContentLength, bytes.size.toString())
            }
            for ((k, v) in extraHeaders) append(k, v)
        }.build()
        HttpResponseData(
            statusCode = status,
            requestTime = GMTDate.START,
            headers = headers,
            version = HttpProtocolVersion.HTTP_1_1,
            body = ByteReadChannel(bytes),
            callContext = request.executionContext,
        )
    }

    private fun withFakeClient(
        baseUrl: String = "http://192.168.1.40",
        token: String = validToken,
        handler: suspend (HttpRequestData) -> HttpResponseData,
        block: suspend (CamxClient, List<HttpRequestData>) -> Unit,
    ) = runTest {
        val recorded = mutableListOf<HttpRequestData>()
        val engine = FakeHttpEngine { request ->
            recorded += request
            handler(request)
        }
        HttpClient(engine) { camxDefaults() }.use { http ->
            block(CamxClient(http, baseUrl, token), recorded)
        }
    }

    @Test
    fun http200MapsOkAsAcceptedAndNonOkAsNotAccepted() = withFakeClient(
        handler = { request ->
            val result = if (request.method == HttpMethod.Get) "ok" else "busy"
            responseOf(HttpStatusCode.OK, validStateJson(result))(request)
        },
    ) { client, _ ->
        val getReply = assertIs<Reply.State>(client.readState())
        assertEquals(200, getReply.httpStatus)
        assertTrue(getReply.accepted)
        assertEquals(FirmwareCode.Ok, getReply.state.resultCode)

        val postReply = assertIs<Reply.State>(client.command("""{"op":"arm","epoch":42,"seq":4}"""))
        assertEquals(200, postReply.httpStatus)
        assertFalse(postReply.accepted)
        assertEquals(FirmwareCode.Busy, postReply.state.resultCode)
    }

    @Test
    fun http400And409ParseValidStateAndRejectBareErrorJson() = runTest {
        for ((status, code) in listOf(HttpStatusCode.BadRequest to "range", HttpStatusCode.Conflict to "busy")) {
            val validEngine = FakeHttpEngine(responseOf(status, validStateJson(code)))
            HttpClient(validEngine) { camxDefaults() }.use { http ->
                val reply = assertIs<Reply.State>(CamxClient(http, "http://10.0.0.5", validToken).readState())
                assertEquals(status.value, reply.httpStatus)
                assertFalse(reply.accepted)
                assertEquals(code, reply.state.result)
            }

            val bareEngine = FakeHttpEngine(responseOf(status, """{"error":"$code"}"""))
            HttpClient(bareEngine) { camxDefaults() }.use { http ->
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://10.0.0.5", validToken).readState())
                assertEquals(FailureKind.InvalidPayload, reply.kind)
                assertEquals("Unexpected reply (HTTP ${status.value})", reply.reason)
            }
        }
    }

    @Test
    fun http401MapsToUnauthorized() = withFakeClient(
        handler = responseOf(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}"""),
    ) { client, _ ->
        assertEquals(Reply.Unauthorized, client.readState())
        assertEquals(Reply.Unauthorized, client.command("""{"op":"stop"}"""))
    }

    @Test
    fun http404And500And302MapToUnexpectedStatus() = runTest {
        for (status in listOf(HttpStatusCode.NotFound, HttpStatusCode.InternalServerError, HttpStatusCode.Found)) {
            val extra = if (status == HttpStatusCode.Found) mapOf(HttpHeaders.Location to "http://evil.example/steal") else emptyMap()
            val engine = FakeHttpEngine(responseOf(status, "body", extraHeaders = extra))
            HttpClient(engine) { camxDefaults() }.use { http ->
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://10.0.0.5", validToken).readState())
                assertEquals(FailureKind.UnexpectedStatus, reply.kind)
                assertEquals("Unexpected reply (HTTP ${status.value})", reply.reason)
            }
        }
    }

    @Test
    fun malformedJsonAndOversizedResponsesMapToInvalidPayload() = runTest {
        val malformedEngine = FakeHttpEngine(responseOf(HttpStatusCode.OK, "{broken"))
        HttpClient(malformedEngine) { camxDefaults() }.use { http ->
            val reply = assertIs<Reply.Failed>(CamxClient(http, "http://10.0.0.5", validToken).readState())
            assertEquals(FailureKind.InvalidPayload, reply.kind)
            assertEquals("Unexpected reply (HTTP 200)", reply.reason)
        }

        val base = validStateJson()
        val exactLimit = base + " ".repeat(MAX_RESPONSE_BYTES - base.length)
        assertEquals(MAX_RESPONSE_BYTES, exactLimit.encodeToByteArray().size)
        for (withLength in listOf(true, false)) {
            val exactEngine = FakeHttpEngine(responseOf(HttpStatusCode.OK, exactLimit, includeContentLength = withLength))
            HttpClient(exactEngine) { camxDefaults() }.use { http ->
                assertTrue(assertIs<Reply.State>(CamxClient(http, "http://10.0.0.5", validToken).readState()).accepted)
            }
        }

        val overLimit = exactLimit + " "
        for (withLength in listOf(true, false)) {
            val oversizedEngine = FakeHttpEngine(responseOf(HttpStatusCode.OK, overLimit, includeContentLength = withLength))
            HttpClient(oversizedEngine) { camxDefaults() }.use { http ->
                val reply = assertIs<Reply.Failed>(CamxClient(http, "http://10.0.0.5", validToken).readState())
                assertEquals(FailureKind.InvalidPayload, reply.kind)
                assertEquals("Response too large", reply.reason)
            }
        }
    }

    @Test
    fun invalidOrCrlfTokensReturnUnauthorizedWithoutCallingEngineOrLeakingToken() = runTest {
        val badTokens = listOf(
            "",
            "has space",
            "secret\r\nX-Injected: yes",
            "secret\nline",
            "x".repeat(API_TOKEN_MAX_BYTES + 1),
        )
        for (bad in badTokens) {
            var engineCalls = 0
            val engine = FakeHttpEngine { request ->
                engineCalls++
                responseOf(HttpStatusCode.OK, validStateJson())(request)
            }
            HttpClient(engine) { camxDefaults() }.use { http ->
                val client = CamxClient(http, "http://10.0.0.5", bad)
                assertEquals(Reply.Unauthorized, client.readState())
                assertEquals(Reply.Unauthorized, client.command("""{"op":"stop"}"""))
                assertEquals(0, engineCalls, "invalid token must never hit engine")
            }
        }
    }

    @Test
    fun timeoutExceptionsMapToReplyTimeout() = runTest {
        val timeouts = listOf<() -> Throwable>(
            { HttpRequestTimeoutException("http://10.0.0.5/api/state", 2_000L) },
            { ConnectTimeoutException("http://10.0.0.5/api/state", null) },
            { SocketTimeoutException("socket timed out") },
        )
        for (createTimeout in timeouts) {
            val engine = FakeHttpEngine { throw createTimeout() }
            HttpClient(engine) { camxDefaults() }.use { http ->
                assertEquals(Reply.Timeout, CamxClient(http, "http://10.0.0.5", validToken).readState())
                assertEquals(Reply.Timeout, CamxClient(http, "http://10.0.0.5", validToken).command("""{"op":"stop"}"""))
            }
        }
    }

    @Test
    fun genericNetworkExceptionIsSanitizedWithoutTokenLeak() = withFakeClient(
        handler = { throw IllegalStateException("Connection failed with Authorization: Bearer $validToken") },
    ) { client, _ ->
        val reply = assertIs<Reply.Failed>(client.readState())
        assertEquals(FailureKind.Network, reply.kind)
        assertEquals("Network error", reply.reason)
        assertFalse(reply.reason.contains(validToken))
    }

    @Test
    fun cancellationExceptionPropagatesWithoutBeingSwallowed() = withFakeClient(
        handler = { throw CancellationException("caller cancelled") },
    ) { client, _ ->
        assertFailsWith<CancellationException> { client.readState() }
        assertFailsWith<CancellationException> { client.command("""{"op":"stop"}""") }
    }

    @Test
    fun midBodyChannelClosurePropagatesCauseAndCancellation() = runTest {
        suspend fun closedMidBodyResponse(
            request: HttpRequestData,
            cause: Throwable,
        ): HttpResponseData {
            val channel = ByteChannel(autoFlush = true)
            // Write a partial prefix under the 4 KiB initial buffer, then cancel mid-stream so the
            // first readAvailable fills 0 < total < buffer.size and the second exits via read < 0.
            channel.writeFully("""{"api":1,"result":"ok"""".encodeToByteArray())
            launch {
                yield()
                channel.cancel(cause)
            }
            val headers = HeadersBuilder().apply {
                append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            }.build()
            return HttpResponseData(
                statusCode = HttpStatusCode.OK,
                requestTime = GMTDate.START,
                headers = headers,
                version = HttpProtocolVersion.HTTP_1_1,
                body = channel,
                callContext = request.executionContext,
            )
        }

        // CancellationException mid-body must rethrow rather than decoding a truncated buffer.
        val cancelEngine = FakeHttpEngine { request ->
            closedMidBodyResponse(request, CancellationException("mid-body cancel"))
        }
        HttpClient(cancelEngine) { camxDefaults() }.use { http ->
            val client = CamxClient(http, "http://10.0.0.5", validToken)
            assertFailsWith<CancellationException> { client.readState() }
            assertFailsWith<CancellationException> { client.command("""{"op":"stop"}""") }
        }

        // Timeout causes mid-body must map to Reply.Timeout rather than InvalidPayload.
        val timeoutCauses = listOf<() -> Throwable>(
            { SocketTimeoutException("mid-body socket timeout") },
            { HttpRequestTimeoutException("http://10.0.0.5/api/state", 2_000L) },
        )
        for (createCause in timeoutCauses) {
            val timeoutEngine = FakeHttpEngine { request -> closedMidBodyResponse(request, createCause()) }
            HttpClient(timeoutEngine) { camxDefaults() }.use { http ->
                val client = CamxClient(http, "http://10.0.0.5", validToken)
                assertEquals(Reply.Timeout, client.readState())
                assertEquals(Reply.Timeout, client.command("""{"op":"stop"}"""))
            }
        }

        // IOException mid-body must map to FailureKind.Network rather than InvalidPayload.
        val ioEngine = FakeHttpEngine { request ->
            closedMidBodyResponse(request, IOException("stream reset with $validToken"))
        }
        HttpClient(ioEngine) { camxDefaults() }.use { http ->
            val reply = assertIs<Reply.Failed>(CamxClient(http, "http://10.0.0.5", validToken).readState())
            assertEquals(FailureKind.Network, reply.kind)
            assertEquals("Network error", reply.reason)
            assertFalse(reply.reason.contains(validToken))
        }
    }

    @Test
    fun exactBufferBoundaryChannelClosurePropagatesCauseAndCancellation() = runTest {
        // Stream valid JSON padded to the exact initial buffer size so ignoring closedCause at
        // total == buffer.size && !channel.awaitContent() would silently return Reply.State.
        val boundaryCases = listOf<Pair<Int, Long?>>(
            4_096 to null,
            256 to 256L,
        )
        for ((prefixSize, declaredLength) in boundaryCases) {
            val prefixBytes = paddedStateJsonBytes(prefixSize)

            val cancelEngine = FakeHttpEngine { request ->
                cancelledPrefixResponse(request, prefixBytes, CancellationException("boundary cancel"), declaredLength)
            }
            HttpClient(cancelEngine) { camxDefaults() }.use { http ->
                val client = CamxClient(http, "http://10.0.0.5", validToken)
                assertFailsWith<CancellationException> { client.readState() }
                assertFailsWith<CancellationException> { client.command("""{"op":"stop"}""") }
            }

            val timeoutEngine = FakeHttpEngine { request ->
                cancelledPrefixResponse(request, prefixBytes, SocketTimeoutException("boundary timeout"), declaredLength)
            }
            HttpClient(timeoutEngine) { camxDefaults() }.use { http ->
                val client = CamxClient(http, "http://10.0.0.5", validToken)
                assertEquals(Reply.Timeout, client.readState())
                assertEquals(Reply.Timeout, client.command("""{"op":"stop"}"""))
            }

            val ioEngine = FakeHttpEngine { request ->
                cancelledPrefixResponse(
                    request,
                    prefixBytes,
                    IOException("boundary reset with $validToken"),
                    declaredLength,
                )
            }
            HttpClient(ioEngine) { camxDefaults() }.use { http ->
                val client = CamxClient(http, "http://10.0.0.5", validToken)
                for (reply in listOf(client.readState(), client.command("""{"op":"stop"}"""))) {
                    val failed = assertIs<Reply.Failed>(reply)
                    assertEquals(FailureKind.Network, failed.kind)
                    assertEquals("Network error", failed.reason)
                    assertFalse(failed.reason.contains(validToken))
                }
            }
        }
    }

    @Test
    fun multiHopWrappedTimeoutExceptionsMapToReplyTimeout() = runTest {
        val wrappedTimeouts = listOf<() -> Throwable>(
            {
                IOException(
                    "outer io failure",
                    IllegalStateException("middle state", SocketTimeoutException("inner socket timeout")),
                )
            },
            {
                IOException(
                    "outer io failure",
                    IllegalStateException("middle state", ConnectTimeoutException("http://10.0.0.5/api/state", null)),
                )
            },
            {
                IOException(
                    "outer io failure",
                    IllegalStateException("middle state", HttpRequestTimeoutException("http://10.0.0.5/api/state", 2_000L)),
                )
            },
        )
        for (createTimeout in wrappedTimeouts) {
            val engine = FakeHttpEngine { throw createTimeout() }
            HttpClient(engine) { camxDefaults() }.use { http ->
                val client = CamxClient(http, "http://10.0.0.5", validToken)
                assertEquals(Reply.Timeout, client.readState())
                assertEquals(Reply.Timeout, client.command("""{"op":"stop"}"""))
            }
        }

        val nonTimeoutEngine = FakeHttpEngine {
            throw IOException("outer $validToken", IllegalStateException("middle", RuntimeException("leaf")))
        }
        HttpClient(nonTimeoutEngine) { camxDefaults() }.use { http ->
            val failed = assertIs<Reply.Failed>(CamxClient(http, "http://10.0.0.5", validToken).readState())
            assertEquals(FailureKind.Network, failed.kind)
            assertEquals("Network error", failed.reason)
            assertFalse(failed.reason.contains(validToken))
        }
    }

    @Test
    fun normalizesTrailingSlashesAndSetsAuthAndConnectionCloseOnGetAndPost() = withFakeClient(
        baseUrl = "http://192.168.1.40///",
        handler = responseOf(HttpStatusCode.OK, validStateJson()),
    ) { client, recorded ->
        val body = """{"op":"heartbeat","epoch":42,"seq":4}"""
        assertIs<Reply.State>(client.readState())
        assertIs<Reply.State>(client.command(body))

        assertEquals(2, recorded.size)
        val getReq = recorded[0]
        assertEquals(HttpMethod.Get, getReq.method)
        assertEquals("http://192.168.1.40/api/state", getReq.url.toString())
        assertEquals("Bearer $validToken", getReq.headers[HttpHeaders.Authorization])
        assertEquals("close", getReq.headers[HttpHeaders.Connection])

        val postReq = recorded[1]
        assertEquals(HttpMethod.Post, postReq.method)
        assertEquals("http://192.168.1.40/api/command", postReq.url.toString())
        assertEquals("Bearer $validToken", postReq.headers[HttpHeaders.Authorization])
        assertEquals("close", postReq.headers[HttpHeaders.Connection])
        val content = assertIs<TextContent>(postReq.body)
        assertEquals(ContentType.Application.Json, content.contentType)
        assertEquals(body, content.text)
    }

    @Test
    fun rejectsInvalidBaseUrlsWithoutCallingEngineOrSendingToken() = runTest {
        val badUrls = listOf(
            "",
            "   ",
            "192.168.1.40",
            "ftp://192.168.1.40",
            "javascript:alert(1)",
            "http://",
            "https://///",
            "http://:80",
            "http://user@192.168.1.40",
            "http://user:pass@192.168.1.40",
            "http://192.168.1.40?foo=bar",
            "http://192.168.1.40/?token=leak",
            "http://192.168.1.40#frag",
            "http://192.168.1.40/api",
            "http://192.168.1.40/sub/",
            "http://192.168.1.40\\evil",
            "http://192.168.1.40 ",
            " http://192.168.1.40",
            "http://192.168.1.40\r\nX-Injected: 1",
            "http://192.168.1.40:0",
            "http://192.168.1.40:65536",
            "http://999.999.999.999",
            "http://fe80::1",
            "http://[bad-ipv6]",
        )
        for (badUrl in badUrls) {
            var engineCalls = 0
            val engine = FakeHttpEngine { request ->
                engineCalls++
                responseOf(HttpStatusCode.OK, validStateJson())(request)
            }
            HttpClient(engine) { camxDefaults() }.use { http ->
                val client = CamxClient(http, badUrl, validToken)
                val readReply = assertIs<Reply.Failed>(client.readState(), "expected failure for $badUrl")
                assertEquals(FailureKind.InvalidRequest, readReply.kind, "url=$badUrl")
                assertEquals("Invalid camera address", readReply.reason)

                val cmdReply = assertIs<Reply.Failed>(client.command("""{"op":"stop"}"""), "expected failure for $badUrl")
                assertEquals(FailureKind.InvalidRequest, cmdReply.kind, "url=$badUrl")
                assertEquals("Invalid camera address", cmdReply.reason)
                assertEquals(0, engineCalls, "invalid baseUrl must never hit engine: $badUrl")
            }
        }

        val validUrls = listOf(
            "https://192.168.1.40:8443/",
            "http://[fe80::1]:8080",
            "http://[::1]",
            "http://camx-mini.local:8080",
        )
        for (goodUrl in validUrls) {
            var engineCalls = 0
            val engine = FakeHttpEngine { request ->
                engineCalls++
                responseOf(HttpStatusCode.OK, validStateJson())(request)
            }
            HttpClient(engine) { camxDefaults() }.use { http ->
                val reply = assertIs<Reply.State>(CamxClient(http, goodUrl, validToken).readState(), "url=$goodUrl")
                assertTrue(reply.accepted)
                assertEquals(1, engineCalls)
            }
        }
    }

    @Test
    fun validatesCommandPayloadBoundsBeforeCallingEngine() = runTest {
        assertEquals(768, MAX_COMMAND_BYTES)

        val exactBody = """{"op":"stop","pad":"""" + "x".repeat(MAX_COMMAND_BYTES - 22) + """"}"""
        assertEquals(MAX_COMMAND_BYTES, exactBody.encodeToByteArray().size)

        val overAsciiBody = exactBody + " "
        assertEquals(MAX_COMMAND_BYTES + 1, overAsciiBody.encodeToByteArray().size)

        // 385 two-byte UTF-8 chars = 770 UTF-8 bytes even though length is 385 <= 768.
        val overUtf8Body = "\u00e9".repeat(385)
        assertTrue(overUtf8Body.length < MAX_COMMAND_BYTES)
        assertTrue(overUtf8Body.encodeToByteArray().size > MAX_COMMAND_BYTES)

        var engineCalls = 0
        val engine = FakeHttpEngine { request ->
            engineCalls++
            responseOf(HttpStatusCode.OK, validStateJson())(request)
        }
        HttpClient(engine) { camxDefaults() }.use { http ->
            val client = CamxClient(http, "http://10.0.0.5", validToken)

            val okReply = assertIs<Reply.State>(client.command(exactBody))
            assertTrue(okReply.accepted)
            assertEquals(1, engineCalls)

            val invalidBodies = listOf(
                "",
                "\u0000",
                """{"op":"stop"}""" + "\u0000",
                overAsciiBody,
                overUtf8Body,
            )
            for (badBody in invalidBodies) {
                val failed = assertIs<Reply.Failed>(client.command(badBody))
                assertEquals(FailureKind.InvalidRequest, failed.kind)
                assertEquals("Invalid command payload", failed.reason)
            }
            assertEquals(1, engineCalls, "invalid command payloads must never hit engine")
        }
    }
}

private class FakeHttpEngine(
    private val handler: suspend (HttpRequestData) -> HttpResponseData,
) : HttpClientEngineBase("camx-fake-engine") {
    override val config: HttpClientEngineConfig = HttpClientEngineConfig()
    override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> = setOf(HttpTimeoutCapability)

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData = handler(data)
}
