package dev.camx.remote

import dev.camx.remote.client.API_TOKEN_MAX_BYTES
import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.Reply
import dev.camx.remote.client.isValidApiToken
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClientTest {
    private fun sampleState(result: String) = DeviceState(
        result = result,
        epoch = 1L,
        seq = 1L,
        armed = false,
        referenced = false,
        stopped = false,
        moving = false,
        axes = listOf(
            Axis(0.0, minimum = -170.0, maximum = 170.0),
            Axis(0.0, minimum = -30.0, maximum = 50.0),
        ),
    )

    @Test
    fun validatesApiTokenBoundariesAndHeaderSafety() {
        assertEquals(512, API_TOKEN_MAX_BYTES)
        assertTrue(isValidApiToken("!"))
        assertTrue(isValidApiToken("~"))
        assertTrue(isValidApiToken("camx_token-0123.ABC+=/!~"))
        assertTrue(isValidApiToken("a".repeat(API_TOKEN_MAX_BYTES)))

        assertFalse(isValidApiToken(""))
        assertFalse(isValidApiToken(" "))
        assertFalse(isValidApiToken("token with space"))
        assertFalse(isValidApiToken("token\twith\ttab"))
        assertFalse(isValidApiToken("token\r\nX-Injected: 1"))
        assertFalse(isValidApiToken("token\nline"))
        assertFalse(isValidApiToken("token\u0000null"))
        assertFalse(isValidApiToken("token\u007Fdel"))
        assertFalse(isValidApiToken("token\u00E9"))
        assertFalse(isValidApiToken("a".repeat(API_TOKEN_MAX_BYTES + 1)))
    }

    @Test
    fun replyStateAcceptedUsesFirmwareCodeAndFailedDefaultsToUnknown() {
        assertTrue(Reply.State(200, sampleState("ok")).accepted)
        assertFalse(Reply.State(200, sampleState("busy")).accepted)
        assertFalse(Reply.State(409, sampleState("ok")).accepted)
        assertFalse(Reply.State(400, sampleState("invalid")).accepted)

        val defaultFailed = Reply.Failed("boom")
        assertEquals("boom", defaultFailed.reason)
        assertEquals(FailureKind.Unknown, defaultFailed.kind)

        val typedFailed = Reply.Failed("Network error", FailureKind.Network)
        assertEquals(FailureKind.Network, typedFailed.kind)
    }
}
