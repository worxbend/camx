package dev.camx.remote.app.ui

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.geometry.Offset
import dev.camx.remote.protocol.JOG_DEFAULT_DEAD_ZONE
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteUiHelpersTest {
    private val saverScope = SaverScope { true }

    @Test
    fun remoteDialogSaverRoundTripsValidStatesAndRejectsCorruptPayloads() {
        val savedNull = with(RemoteDialogSaver) { saverScope.save(null) }
        assertNull(savedNull?.let(RemoteDialogSaver::restore))

        val savedReference = with(RemoteDialogSaver) { saverScope.save(RemoteDialog.Reference) }
        assertEquals(RemoteDialog.Reference, savedReference?.let(RemoteDialogSaver::restore))

        for (slot in listOf(0, PRESET_SLOTS - 1)) {
            val expected = RemoteDialog.Preset(slot)
            val saved = with(RemoteDialogSaver) { saverScope.save(expected) }
            assertEquals(expected, saved?.let(RemoteDialogSaver::restore))
        }

        assertNull(RemoteDialogSaver.restore(listOf("preset", -1)))
        assertNull(RemoteDialogSaver.restore(listOf("preset", PRESET_SLOTS)))
        assertNull(RemoteDialogSaver.restore(listOf("preset", "not-an-int")))
        assertNull(RemoteDialogSaver.restore(listOf("unknown")))
    }

    @Test
    fun snapSpeedScaleQuantizesToSharedStepGridAndClampsBounds() {
        assertEquals(SPEED_SCALE_MIN, snapSpeedScale(0.0f))
        assertEquals(SPEED_SCALE_MIN, snapSpeedScale(-0.5f))
        assertEquals(0.05, snapSpeedScale(0.05f))
        assertEquals(0.15, snapSpeedScale(0.14f))
        assertEquals(0.30, snapSpeedScale(0.31f))
        assertEquals(0.75, snapSpeedScale(0.749f))
        assertEquals(SPEED_SCALE_MAX, snapSpeedScale(1.0f))
        assertEquals(SPEED_SCALE_MAX, snapSpeedScale(1.5f))
        assertEquals(SPEED_SCALE_MAX, snapSpeedScale(Float.NaN))
        assertEquals(SPEED_SCALE_MAX, snapSpeedScale(Float.POSITIVE_INFINITY))
    }

    @Test
    fun filterSignedDecimalInputAllowsSignedDecimalsAndRejectsInvalidCharacters() {
        assertEquals("", filterSignedDecimalInput(""))
        assertEquals("-", filterSignedDecimalInput("-"))
        assertEquals("-12.5", filterSignedDecimalInput("-12.5"))
        assertEquals("-12,5", filterSignedDecimalInput("-12,5"))
        assertEquals("+45.0", filterSignedDecimalInput("+45.0"))
        assertEquals("-30", filterSignedDecimalInput("\u221230"))
        assertEquals("12.34", filterSignedDecimalInput("12.3.4"))
        assertEquals("12,34", filterSignedDecimalInput("12,3.4"))
        assertEquals("123", filterSignedDecimalInput("12-3"))
        assertEquals("-12.5", filterSignedDecimalInput("abc-12.5xyz"))
        assertEquals("-30", filterSignedDecimalInput("--30"))
    }

    @Test
    fun toggleAngleSignFlipsLeadingSignAcrossBoundaryCases() {
        assertEquals("-", toggleAngleSign(""))
        assertEquals("", toggleAngleSign("-"))
        assertEquals("-0", toggleAngleSign("0"))
        assertEquals("0", toggleAngleSign("-0"))
        assertEquals("-15.5", toggleAngleSign("15.5"))
        assertEquals("15.5", toggleAngleSign("-15.5"))
        assertEquals("-15.5", toggleAngleSign("+15.5"))
        assertEquals("10", toggleAngleSign("\u221210"))
        assertEquals("-12", toggleAngleSign(" 12 "))
    }

    @Test
    fun resolveDisplayedSpeedScalePrefersActiveOverrideAndClampsBounds() {
        assertEquals(0.4, resolveDisplayedSpeedScale(0.4, SpeedOverride.None))
        assertEquals(SPEED_SCALE_MIN, resolveDisplayedSpeedScale(0.0, SpeedOverride.None))
        assertEquals(SPEED_SCALE_MAX, resolveDisplayedSpeedScale(2.0, SpeedOverride.None))
        assertEquals(SPEED_SCALE_MAX, resolveDisplayedSpeedScale(Double.NaN, SpeedOverride.None))
        assertEquals(SPEED_SCALE_MAX, resolveDisplayedSpeedScale(Double.POSITIVE_INFINITY, SpeedOverride.None))

        assertEquals(0.65, resolveDisplayedSpeedScale(0.4, SpeedOverride.Dragging(0.65f)), 1e-6)
        assertEquals(SPEED_SCALE_MIN, resolveDisplayedSpeedScale(0.4, SpeedOverride.Dragging(-0.2f)))
        assertEquals(SPEED_SCALE_MAX, resolveDisplayedSpeedScale(0.4, SpeedOverride.Dragging(1.5f)))
        assertEquals(SPEED_SCALE_MAX, resolveDisplayedSpeedScale(0.4, SpeedOverride.Dragging(Float.NaN)))

        assertEquals(0.75, resolveDisplayedSpeedScale(0.4, SpeedOverride.Pending(0.75, requestId = 1L)))
        assertEquals(SPEED_SCALE_MIN, resolveDisplayedSpeedScale(0.4, SpeedOverride.Pending(0.01, requestId = 2L)))
        assertEquals(SPEED_SCALE_MAX, resolveDisplayedSpeedScale(0.4, SpeedOverride.Pending(Double.NaN, requestId = 3L)))
    }

    @Test
    fun commitSpeedOverrideTransitionsAndAdvancesRequestIdOnRepeatedCommit() {
        assertEquals(
            SpeedOverride.None,
            commitSpeedOverride(
                current = SpeedOverride.Dragging(0.5f),
                deviceSpeedScale = 1.0,
                enabled = false,
                nextRequestId = 1L,
            ),
        )
        assertEquals(
            SpeedOverride.None,
            commitSpeedOverride(
                current = SpeedOverride.None,
                deviceSpeedScale = 1.0,
                enabled = true,
                nextRequestId = 1L,
            ),
        )
        assertEquals(
            SpeedOverride.None,
            commitSpeedOverride(
                current = SpeedOverride.Pending(0.5, requestId = 1L),
                deviceSpeedScale = 1.0,
                enabled = true,
                nextRequestId = 2L,
            ),
        )

        // Snapping to the current device speed yields None (no redundant command).
        assertEquals(
            SpeedOverride.None,
            commitSpeedOverride(
                current = SpeedOverride.Dragging(0.51f),
                deviceSpeedScale = 0.50,
                enabled = true,
                nextRequestId = 1L,
            ),
        )

        // First commit to 0.50 produces Pending(0.50, 1L); re-committing 0.50 advances requestId.
        val firstCommit = commitSpeedOverride(
            current = SpeedOverride.Dragging(0.49f),
            deviceSpeedScale = 1.0,
            enabled = true,
            nextRequestId = 1L,
        )
        assertEquals(SpeedOverride.Pending(scale = 0.50, requestId = 1L), firstCommit)

        val repeatedCommit = commitSpeedOverride(
            current = SpeedOverride.Dragging(0.50f),
            deviceSpeedScale = 1.0,
            enabled = true,
            nextRequestId = 2L,
        )
        assertEquals(SpeedOverride.Pending(scale = 0.50, requestId = 2L), repeatedCommit)
        assertNotEquals(firstCommit, repeatedCommit)

        // Non-finite drag value snaps to SPEED_SCALE_MAX and compares safely against device speed.
        assertEquals(
            SpeedOverride.Pending(scale = SPEED_SCALE_MAX, requestId = 3L),
            commitSpeedOverride(
                current = SpeedOverride.Dragging(Float.NaN),
                deviceSpeedScale = 0.50,
                enabled = true,
                nextRequestId = 3L,
            ),
        )
        assertEquals(
            SpeedOverride.None,
            commitSpeedOverride(
                current = SpeedOverride.Dragging(1.0f),
                deviceSpeedScale = Double.NaN,
                enabled = true,
                nextRequestId = 4L,
            ),
        )
    }

    @Test
    fun normalizePadOffsetGuardsDegenerateAndNonFiniteInputsAndClampsToUnitDisk() {
        val center = Offset(100f, 100f)

        // Degenerate or non-finite radii return Offset.Zero.
        assertEquals(Offset.Zero, normalizePadOffset(Offset(150f, 100f), center, radius = 0f))
        assertEquals(Offset.Zero, normalizePadOffset(Offset(150f, 100f), center, radius = -10f))
        assertEquals(Offset.Zero, normalizePadOffset(Offset(150f, 100f), center, radius = Float.NaN))
        assertEquals(Offset.Zero, normalizePadOffset(Offset(150f, 100f), center, radius = Float.POSITIVE_INFINITY))
        assertEquals(Offset.Zero, normalizePadOffset(Offset(150f, 100f), center, radius = Float.NEGATIVE_INFINITY))

        // Non-finite position or center return Offset.Zero.
        assertEquals(Offset.Zero, normalizePadOffset(Offset.Unspecified, center, radius = 100f))
        assertEquals(Offset.Zero, normalizePadOffset(Offset.Infinite, center, radius = 100f))
        assertEquals(Offset.Zero, normalizePadOffset(Offset(Float.NaN, 100f), center, radius = 100f))
        assertEquals(Offset.Zero, normalizePadOffset(Offset(120f, 100f), Offset.Unspecified, radius = 100f))
        assertEquals(Offset.Zero, normalizePadOffset(Offset(120f, 100f), Offset.Infinite, radius = 100f))

        // Center, interior, and exact unit-circle boundary map linearly without clamping.
        assertEquals(Offset.Zero, normalizePadOffset(center, center, radius = 100f))
        assertEquals(Offset(0.5f, 0f), normalizePadOffset(Offset(150f, 100f), center, radius = 100f))
        assertEquals(Offset(0f, -0.25f), normalizePadOffset(Offset(100f, 75f), center, radius = 100f))
        assertEquals(Offset(1f, 0f), normalizePadOffset(Offset(200f, 100f), center, radius = 100f))

        // Positions outside the radius clamp onto the unit circle preserving direction.
        assertEquals(Offset(1f, 0f), normalizePadOffset(Offset(400f, 100f), center, radius = 100f))
        assertEquals(Offset(0f, -1f), normalizePadOffset(Offset(100f, -400f), center, radius = 100f))

        val diagonal = normalizePadOffset(Offset(200f, 200f), center, radius = 100f)
        val expectedComponent = (1.0 / sqrt(2.0)).toFloat()
        assertTrue(abs(diagonal.x - expectedComponent) < 1e-5f)
        assertTrue(abs(diagonal.y - expectedComponent) < 1e-5f)
        assertTrue(abs(hypot(diagonal.x, diagonal.y) - 1f) < 1e-5f)

        // Extreme finite Float coordinates clamp cleanly without overflowing to NaN.
        assertEquals(
            Offset(1f, 0f),
            normalizePadOffset(
                position = Offset(Float.MAX_VALUE, 0f),
                center = Offset(-Float.MAX_VALUE, 0f),
                radius = 1f,
            ),
        )
    }

    @Test
    fun padOffsetToJogVectorAppliesDeadZoneYInversionAxisLockAndNonFiniteGuards() {
        // Zero and dead zone interior/boundary map to JogVector.Zero.
        assertEquals(JogVector.Zero, padOffsetToJogVector(Offset.Zero))
        assertEquals(JogVector.Zero, padOffsetToJogVector(Offset(0.10f, -0.10f)))
        assertEquals(JogVector.Zero, padOffsetToJogVector(Offset(JOG_DEFAULT_DEAD_ZONE.toFloat(), 0f)))

        // Cardinal unit offsets map to full pan/tilt with screen Y inverted (+tilt is up).
        assertEquals(JogVector(1.0, 0.0), padOffsetToJogVector(Offset(1f, 0f)))
        assertEquals(JogVector(-1.0, 0.0), padOffsetToJogVector(Offset(-1f, 0f)))
        assertEquals(JogVector(0.0, 1.0), padOffsetToJogVector(Offset(0f, -1f)))
        assertEquals(JogVector(0.0, -1.0), padOffsetToJogVector(Offset(0f, 1f)))

        // Diagonal up-right engages both +pan and +tilt.
        val upRight = padOffsetToJogVector(Offset(0.7071f, -0.7071f))
        assertTrue(upRight.pan > 0.0)
        assertTrue(upRight.tilt > 0.0)

        // Axis lock suppresses minor perpendicular drift.
        val rightWithDrift = padOffsetToJogVector(Offset(0.8f, -0.1f))
        assertTrue(rightWithDrift.pan > 0.0)
        assertEquals(0.0, rightWithDrift.tilt)

        val upWithDrift = padOffsetToJogVector(Offset(0.1f, -0.8f))
        assertEquals(0.0, upWithDrift.pan)
        assertTrue(upWithDrift.tilt > 0.0)

        // Out-of-unit-disk input clamps to protocol bounds; non-finite input returns Zero.
        assertEquals(JogVector(1.0, 0.0), padOffsetToJogVector(Offset(2f, 0f)))
        assertEquals(JogVector.Zero, padOffsetToJogVector(Offset.Unspecified))
        assertEquals(JogVector.Zero, padOffsetToJogVector(Offset.Infinite))
        assertEquals(JogVector.Zero, padOffsetToJogVector(Offset(Float.NaN, 0f)))
        assertEquals(JogVector.Zero, padOffsetToJogVector(Offset(0f, Float.NEGATIVE_INFINITY)))
    }
}
