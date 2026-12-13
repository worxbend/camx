package dev.camx.remote

import dev.camx.remote.client.FailureKind
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.session.MSG_INVALID_ADDRESS
import dev.camx.remote.session.MSG_NOT_OWNED
import dev.camx.remote.session.MSG_OFFLINE
import dev.camx.remote.session.MSG_SEQ_EXHAUSTED
import dev.camx.remote.session.MSG_STOP_UNCONFIRMED
import dev.camx.remote.session.MSG_UNAUTHORIZED
import dev.camx.remote.session.MSG_UNEXPECTED_REPLY
import dev.camx.remote.session.friendlyResult
import dev.camx.remote.session.msgCommandFailed
import dev.camx.remote.session.msgRefreshFailed
import dev.camx.remote.session.msgTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessagesTest {
    @Test
    fun friendlyResultMapsEveryKnownAndUnknownFirmwareCode() {
        val expectations = listOf(
            FirmwareCode.Busy to "Camera is busy. Wait for the motion to finish.",
            FirmwareCode.NotArmed to "Arm the motors first.",
            FirmwareCode.NotReferenced to "Set the reference first.",
            FirmwareCode.Stopped to "STOP is latched. Disarm, then set the reference again.",
            FirmwareCode.Stale to "Another controller used this camera. Session refreshed; arm again to move.",
            FirmwareCode.Range to "That is outside the camera's limits.",
            FirmwareCode.Invalid to "The camera rejected this request.",
            FirmwareCode.Storage to "The camera could not save to its storage.",
            FirmwareCode.TimingFault to "Motor timing fault. Disarm and set the reference again.",
            FirmwareCode.Ok to "Camera answered \"ok\".",
            FirmwareCode.Unknown("new_error") to "Camera answered \"new_error\".",
        )
        for ((code, expected) in expectations) {
            assertEquals(expected, friendlyResult(code))
            assertEquals(expected, friendlyResult(code.wireValue))
        }
    }

    @Test
    fun timeoutAndCommandFailedMessagesIncludeOpAndNeverRetryGuidance() {
        assertEquals(
            "No reply in 2 s. \"arm\" was not retried; reading the camera state.",
            msgTimeout("arm"),
        )
        assertEquals(
            "No reply in 2 s. \"preset_move\" was not retried; reading the camera state.",
            msgTimeout("preset_move"),
        )
        assertEquals(
            "Could not confirm \"center\". It was not retried; reading the camera state.",
            msgCommandFailed("center"),
        )
        assertEquals(
            "Could not confirm \"disarm\". It was not retried; reading the camera state.",
            msgCommandFailed("disarm"),
        )
    }

    @Test
    fun refreshFailedMapsEveryFailureKind() {
        assertEquals(
            "Unexpected reply from camera. Check the address and firmware version.",
            MSG_UNEXPECTED_REPLY,
        )
        assertEquals(
            "Invalid camera address. Check the host and port.",
            MSG_INVALID_ADDRESS,
        )
        val expectations = listOf(
            FailureKind.InvalidPayload to MSG_UNEXPECTED_REPLY,
            FailureKind.UnexpectedStatus to MSG_UNEXPECTED_REPLY,
            FailureKind.InvalidRequest to MSG_INVALID_ADDRESS,
            FailureKind.Network to MSG_OFFLINE,
            FailureKind.Unknown to MSG_OFFLINE,
        )
        assertEquals(FailureKind.entries.size, expectations.size)
        for ((kind, expected) in expectations) {
            assertEquals(expected, msgRefreshFailed(kind), "mismatch for $kind")
        }
    }

    @Test
    fun constantMessagesAreNonBlankAndDistinct() {
        val messages = listOf(
            MSG_UNAUTHORIZED,
            MSG_OFFLINE,
            MSG_NOT_OWNED,
            MSG_STOP_UNCONFIRMED,
            MSG_SEQ_EXHAUSTED,
            MSG_UNEXPECTED_REPLY,
            MSG_INVALID_ADDRESS,
        )
        assertTrue(messages.all { it.isNotBlank() })
        assertEquals(messages.size, messages.toSet().size)
    }
}
