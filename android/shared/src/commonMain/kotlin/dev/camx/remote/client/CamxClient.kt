package dev.camx.remote.client

import dev.camx.remote.protocol.parseDeviceState
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentLength
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException

const val REQUEST_TIMEOUT_MS = 2_000L
const val API_TOKEN_MAX_BYTES = 512

internal const val MAX_RESPONSE_BYTES = 32 * 1024

/**
 * Valid API tokens are non-empty, at most [API_TOKEN_MAX_BYTES] bytes, and contain only
 * printable non-whitespace US-ASCII (0x21..0x7E) to prevent HTTP header injection.
 */
fun isValidApiToken(token: String): Boolean =
    token.isNotEmpty() &&
        token.length <= API_TOKEN_MAX_BYTES &&
        token.all { it in '!'..'~' }

/** Shared client settings: short deadlines, no redirects, no keep-alive surprises. */
fun HttpClientConfig<*>.camxDefaults() {
    expectSuccess = false
    followRedirects = false
    install(HttpTimeout) {
        requestTimeoutMillis = REQUEST_TIMEOUT_MS
        connectTimeoutMillis = REQUEST_TIMEOUT_MS
        socketTimeoutMillis = REQUEST_TIMEOUT_MS
    }
}

/**
 * HTTP API v1 client. The token only goes into the Authorization header and is never
 * logged. POST bodies are [TextContent], so Ktor sends a Content-Length, never chunked.
 */
class CamxClient(
    private val http: HttpClient,
    baseUrl: String,
    private val token: String,
) : CamxTransport {
    private val normalizedBaseUrl = baseUrl.trimEnd('/')

    override suspend fun readState(): Reply = exchange {
        http.prepareGet("$normalizedBaseUrl/api/state") { auth() }
    }

    override suspend fun command(body: String): Reply = exchange {
        http.preparePost("$normalizedBaseUrl/api/command") {
            auth()
            setBody(TextContent(body, ContentType.Application.Json))
        }
    }

    private fun HttpRequestBuilder.auth() {
        header(HttpHeaders.Authorization, "Bearer $token")
        header(HttpHeaders.Connection, "close")
    }

    private suspend fun exchange(prepare: suspend () -> HttpStatement): Reply {
        if (!isValidApiToken(token)) return Reply.Unauthorized
        return try {
            prepare().execute { response -> parseReply(response) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: HttpRequestTimeoutException) {
            Reply.Timeout
        } catch (_: ConnectTimeoutException) {
            Reply.Timeout
        } catch (_: SocketTimeoutException) {
            Reply.Timeout
        } catch (_: Exception) {
            // Never forward raw Ktor/OkHttp exception text: it can embed request headers or tokens.
            Reply.Failed("Network error", FailureKind.Network)
        }
    }

    private suspend fun parseReply(response: HttpResponse): Reply = when (val status = response.status.value) {
        HttpStatusCode.Unauthorized.value -> Reply.Unauthorized
        HttpStatusCode.OK.value,
        HttpStatusCode.BadRequest.value,
        HttpStatusCode.Conflict.value -> parseStateReply(response, status)
        else -> Reply.Failed("Unexpected reply (HTTP $status)", FailureKind.UnexpectedStatus)
    }

    private suspend fun parseStateReply(response: HttpResponse, status: Int): Reply {
        val text = readBoundedBody(response)
            ?: return Reply.Failed("Response too large", FailureKind.InvalidPayload)
        val state = parseDeviceState(text)
            ?: return Reply.Failed("Unexpected reply (HTTP $status)", FailureKind.InvalidPayload)
        return Reply.State(status, state)
    }

    private suspend fun readBoundedBody(response: HttpResponse): String? {
        val declaredLength = response.contentLength()
        if (declaredLength != null && declaredLength > MAX_RESPONSE_BYTES) return null

        val channel = response.bodyAsChannel()
        val buffer = ByteArray(MAX_RESPONSE_BYTES + 1)
        var total = 0
        while (total < buffer.size) {
            val read = channel.readAvailable(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        if (total > MAX_RESPONSE_BYTES) {
            channel.cancel()
            return null
        }
        return buffer.decodeToString(startIndex = 0, endIndex = total)
    }
}
