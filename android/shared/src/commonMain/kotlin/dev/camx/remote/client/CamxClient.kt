package dev.camx.remote.client

import dev.camx.remote.protocol.isValidBracketlessIpv6
import dev.camx.remote.protocol.isValidIpv4
import dev.camx.remote.protocol.parseDeviceState
import dev.camx.remote.protocol.parsePort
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
const val MAX_COMMAND_BYTES = 768

internal const val MAX_RESPONSE_BYTES = 32 * 1024
private const val MIN_RESPONSE_BUFFER_BYTES = 256
private const val DEFAULT_RESPONSE_BUFFER_BYTES = 4_096
private const val MAX_HOSTNAME_LENGTH = 253
private const val MAX_HOST_LABEL_LENGTH = 63
private const val MAX_CAUSE_DEPTH = 16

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
    private val hasValidBaseUrl = isValidBaseUrl(normalizedBaseUrl)

    override suspend fun readState(): Reply = exchange {
        http.prepareGet("$normalizedBaseUrl/api/state") { auth() }
    }

    override suspend fun command(body: String): Reply {
        if (!isValidCommandBody(body)) {
            return Reply.Failed("Invalid command payload", FailureKind.InvalidRequest)
        }
        return exchange {
            http.preparePost("$normalizedBaseUrl/api/command") {
                auth()
                setBody(TextContent(body, ContentType.Application.Json))
            }
        }
    }

    private fun HttpRequestBuilder.auth() {
        header(HttpHeaders.Authorization, "Bearer $token")
        header(HttpHeaders.Connection, "close")
    }

    private suspend fun exchange(prepare: suspend () -> HttpStatement): Reply {
        if (!hasValidBaseUrl) return Reply.Failed("Invalid camera address", FailureKind.InvalidRequest)
        if (!isValidApiToken(token)) return Reply.Unauthorized
        return try {
            prepare().execute { response -> parseReply(response) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Ktor's ByteChannel.closedCause wraps non-CopyableThrowable causes (like SocketTimeoutException)
            // in ClosedByteChannelException, so walk the cause chain to preserve Reply.Timeout classification.
            if (e.hasTimeoutCause()) {
                Reply.Timeout
            } else {
                // Never forward raw Ktor/OkHttp exception text: it can embed request headers or tokens.
                Reply.Failed("Network error", FailureKind.Network)
            }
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
        var buffer = ByteArray(initialResponseBufferSize(declaredLength))
        var total = 0
        while (true) {
            if (total == buffer.size) {
                if (!channel.awaitContent()) {
                    channel.closedCause?.let { throw it }
                    break
                }
                if (total == MAX_RESPONSE_BYTES) {
                    channel.cancel()
                    return null
                }
                buffer = buffer.copyOf((buffer.size * 2).coerceAtMost(MAX_RESPONSE_BYTES + 1))
            }
            val read = channel.readAvailable(buffer, total, buffer.size - total)
            if (read < 0) {
                channel.closedCause?.let { throw it }
                break
            }
            total += read
            if (total > MAX_RESPONSE_BYTES) {
                channel.cancel()
                return null
            }
        }
        return buffer.decodeToString(startIndex = 0, endIndex = total)
    }
}

private fun Throwable.hasTimeoutCause(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        if (current is HttpRequestTimeoutException ||
            current is ConnectTimeoutException ||
            current is SocketTimeoutException
        ) {
            return true
        }
        val next = current.cause
        if (next === current) break
        current = next
        depth++
    }
    return false
}

private fun initialResponseBufferSize(declaredLength: Long?): Int =
    if (declaredLength != null && declaredLength in 0L..MAX_RESPONSE_BYTES.toLong()) {
        declaredLength.toInt().coerceAtLeast(MIN_RESPONSE_BUFFER_BYTES)
    } else {
        DEFAULT_RESPONSE_BUFFER_BYTES
    }

private fun isValidCommandBody(body: String): Boolean =
    body.isNotEmpty() &&
        body.length <= MAX_COMMAND_BYTES &&
        '\u0000' !in body &&
        body.encodeToByteArray().size <= MAX_COMMAND_BYTES

private fun isValidBaseUrl(normalizedBaseUrl: String): Boolean {
    if (normalizedBaseUrl.isEmpty() || !normalizedBaseUrl.all { it in '!'..'~' }) return false
    val schemeEnd = normalizedBaseUrl.indexOf("://")
    if (schemeEnd <= 0) return false
    val scheme = normalizedBaseUrl.substring(0, schemeEnd)
    if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) return false
    val authority = normalizedBaseUrl.substring(schemeEnd + 3)
    if (authority.isEmpty()) return false
    if (authority.any { it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' }) return false
    return isValidAuthority(authority)
}

private fun isValidAuthority(authority: String): Boolean {
    if (authority.startsWith('[')) {
        val closeBracket = authority.indexOf(']')
        if (closeBracket <= 1) return false
        val ipv6Host = authority.substring(1, closeBracket)
        if (!isValidBracketlessIpv6(ipv6Host)) return false
        val remainder = authority.substring(closeBracket + 1)
        return remainder.isEmpty() || (remainder.startsWith(':') && parsePort(remainder.substring(1)) != null)
    }
    if ('[' in authority || ']' in authority) return false
    val colon = authority.indexOf(':')
    val host = if (colon < 0) {
        authority
    } else {
        if (authority.indexOf(':', colon + 1) >= 0) return false
        if (parsePort(authority.substring(colon + 1)) == null) return false
        authority.substring(0, colon)
    }
    return isValidHostNameOrIpv4(host)
}

private fun isValidHostNameOrIpv4(host: String): Boolean {
    if (host.isEmpty() || host.length > MAX_HOSTNAME_LENGTH) return false
    val labels = host.split('.')
    if (labels.any { it.isEmpty() || it.length > MAX_HOST_LABEL_LENGTH }) return false
    val validLabels = labels.all { label ->
        label.first().isAsciiAlnum() &&
            label.last().isAsciiAlnum() &&
            label.all { it.isAsciiAlnum() || it == '-' }
    }
    if (!validLabels) return false
    // Numeric-only labels must satisfy strict IPv4 octet bounds rather than passing as DNS labels.
    return if (labels.all { label -> label.all { it in '0'..'9' } }) isValidIpv4(host) else true
}

private fun Char.isAsciiAlnum(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
