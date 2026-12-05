package dev.camx.remote.client

import dev.camx.remote.protocol.parseDeviceState
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException

const val REQUEST_TIMEOUT_MS = 2_000L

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
    private val baseUrl: String,
    private val token: String,
) : CamxTransport {

    override suspend fun readState(): Reply = exchange {
        http.get("$baseUrl/api/state") { auth() }
    }

    override suspend fun command(body: String): Reply = exchange {
        http.post("$baseUrl/api/command") {
            auth()
            setBody(TextContent(body, ContentType.Application.Json))
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.auth() {
        header(HttpHeaders.Authorization, "Bearer $token")
        header(HttpHeaders.Connection, "close")
    }

    private suspend fun exchange(call: suspend () -> HttpResponse): Reply = try {
        val response = call()
        val status = response.status.value
        if (status == 401) {
            Reply.Unauthorized
        } else {
            val state = parseDeviceState(response.bodyAsText())
            if (state != null && status in setOf(200, 400, 409)) Reply.State(status, state)
            else Reply.Failed("Unexpected reply (HTTP $status)")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: HttpRequestTimeoutException) {
        Reply.Timeout
    } catch (_: ConnectTimeoutException) {
        Reply.Timeout
    } catch (_: SocketTimeoutException) {
        Reply.Timeout
    } catch (e: Exception) {
        Reply.Failed(e.message ?: "Network error")
    }
}
