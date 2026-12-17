package dev.camx.remote.app.ui

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.camx.remote.protocol.JOG_DEFAULT_DEAD_ZONE
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    @Test
    fun isWideRemoteWidthGuardsBoundaryAndNonFiniteValues() {
        assertFalse(isWideRemoteWidth(599.dp))
        assertTrue(isWideRemoteWidth(600.dp))
        assertTrue(isWideRemoteWidth(840.dp))
        assertFalse(isWideRemoteWidth(Dp.Unspecified))
        assertFalse(isWideRemoteWidth(Dp.Infinity))
    }

    @Test
    fun resolveRemoteLayoutSizesCompactPanelsAndWrapsNarrowControls() {
        // 320dp phone: 280dp panel -> 2 preset columns and wrapped controls.
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 320.dp, heightDp = 800.dp, fontScale = 1.0f),
        )
        // 340dp phone: 300dp panel -> 2 preset columns (4 need a 316dp panel); controls wrap below a 320dp panel.
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 340.dp, heightDp = 800.dp, fontScale = 1.0f),
        )
        // 360dp phone: 320dp panel -> 4 preset columns and single-row controls.
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 360.dp, heightDp = 800.dp, fontScale = 1.0f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 599.dp, heightDp = 800.dp, fontScale = 1.0f),
        )
        // Horizontal insets reduce effective compact panel width; negative insets clamp to 0dp.
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 360.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = 40.dp),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 360.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = (-20).dp),
        )
    }

    @Test
    fun controlButtonsWrapBeforeTheReferenceLabelWouldEllipsizeAtModerateFontScales() {
        // One-row label width per button: (panel - 40 card - 20 gaps) / 3 - 16 padding; "Reference" in
        // labelLarge needs about 66 dp x fontScale, i.e. panel >= 198 x fontScale + 108.
        fun wraps(widthDp: Dp, fontScale: Float) =
            resolveRemoteLayout(widthDp = widthDp, heightDp = 800.dp, fontScale = fontScale).wrapControlButtons

        assertFalse(wraps(360.dp, 1.0f), "panel 320 dp fits 66 dp labels at the default font")
        assertTrue(wraps(360.dp, 1.1f), "panel 320 dp leaves 70.7 dp; the label needs 72.6 dp")
        assertTrue(wraps(360.dp, 1.15f), "Android's first larger font step")
        assertTrue(wraps(384.dp, 1.29f), "panel 344 dp leaves 78.7 dp; the label needs 85.1 dp")
        assertFalse(wraps(411.dp, 1.15f), "panel 371 dp leaves 87.7 dp; the label needs 75.9 dp")
        // Wide: right pane at 680 dp is 341 dp; at 1.29 the label would need 85.1 dp of 77.7 dp.
        assertFalse(wraps(680.dp, 1.0f))
        assertTrue(wraps(680.dp, 1.29f))
        // Fonts smaller than default never wrap a panel that fits at 1.0.
        assertFalse(wraps(360.dp, 0.85f))
    }

    @Test
    fun resolveRemoteLayoutSizesTwoPaneRightPanelWithHorizontalInsets() {
        // 600dp two-pane: right pane is 297dp (0dp insets) and 257.4dp (72dp insets) -> 2 columns + wrapped controls.
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 600.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = 0.dp),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 600.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = 72.dp),
        )

        // 640dp two-pane: right pane is 319dp at 0dp insets (4 cols, wrap) and 279.4dp at 72dp insets (2 cols, wrap).
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 640.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = 0.dp),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 640.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = 72.dp),
        )

        // 680dp two-pane: 341dp at 0dp insets (4 cols, single row)
        // vs 301.4dp at 72dp insets (2 cols, wrapped controls).
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 680.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = 0.dp),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 680.dp, heightDp = 800.dp, fontScale = 1.0f, horizontalInsetsDp = 72.dp),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 719.dp, heightDp = 800.dp, fontScale = 1.0f),
        )
    }

    @Test
    fun resolveRemoteLayoutProtectsJogPadOnWideShortLargeFontAndNonFiniteWindows() {
        // Wide landscape windows shorter than 680dp keep readout in the right pane so JogPad is never crushed.
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = 420.dp, fontScale = 1.0f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = 420.dp, fontScale = 1.0f, horizontalInsetsDp = 72.dp),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 720.dp, heightDp = 679.dp, fontScale = 1.0f),
        )

        // Tall-wide tablet windows at normal font scale keep 4 columns and single-row controls even with 72dp insets.
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = true,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 720.dp, heightDp = 680.dp, fontScale = 1.0f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = true,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 720.dp, heightDp = 680.dp, fontScale = 1.0f, horizontalInsetsDp = 72.dp),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = true,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = 760.dp, fontScale = 1.29f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = true,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = 760.dp, fontScale = 1.0f, horizontalInsetsDp = 72.dp),
        )

        // Large font scales push readout to the scrollable right pane, wrap controls, and drop presets to 2 columns.
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 360.dp, heightDp = 800.dp, fontScale = LARGE_FONT_SCALE_THRESHOLD),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 720.dp, heightDp = 680.dp, fontScale = LARGE_FONT_SCALE_THRESHOLD),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = 760.dp, fontScale = 1.5f),
        )

        // Unspecified or non-finite inputs fail conservatively.
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = Dp.Unspecified, heightDp = 760.dp, fontScale = 1.0f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = false,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = Dp.Infinity, heightDp = 760.dp, fontScale = 1.0f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = Dp.Unspecified, fontScale = 1.0f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 4,
                wrapControlButtons = false,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = Dp.Infinity, fontScale = 1.0f),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = 760.dp, fontScale = Float.NaN),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = false,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(widthDp = 840.dp, heightDp = 760.dp, fontScale = Float.POSITIVE_INFINITY),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = true,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(
                widthDp = 840.dp,
                heightDp = 760.dp,
                fontScale = 1.0f,
                horizontalInsetsDp = Dp.Unspecified,
            ),
        )
        assertEquals(
            RemoteLayoutSpec(
                isWide = true,
                readoutInLeftPane = true,
                presetColumns = 2,
                wrapControlButtons = true,
            ),
            resolveRemoteLayout(
                widthDp = 840.dp,
                heightDp = 760.dp,
                fontScale = 1.0f,
                horizontalInsetsDp = Dp.Infinity,
            ),
        )
    }

    @Test
    fun resolvePresetTapModeCoversAllAvailabilityCombinations() {
        assertEquals(PresetTapMode.Recall, resolvePresetTapMode(presetValid = true, canRecall = true, canEdit = true))
        assertEquals(PresetTapMode.Recall, resolvePresetTapMode(presetValid = true, canRecall = true, canEdit = false))
        assertEquals(
            PresetTapMode.EditWhenRecallUnavailable,
            resolvePresetTapMode(presetValid = true, canRecall = false, canEdit = true),
        )
        assertEquals(PresetTapMode.Disabled, resolvePresetTapMode(presetValid = true, canRecall = false, canEdit = false))
        assertEquals(PresetTapMode.SaveEmpty, resolvePresetTapMode(presetValid = false, canRecall = true, canEdit = true))
        assertEquals(PresetTapMode.Disabled, resolvePresetTapMode(presetValid = false, canRecall = true, canEdit = false))
        assertEquals(PresetTapMode.SaveEmpty, resolvePresetTapMode(presetValid = false, canRecall = false, canEdit = true))
        assertEquals(PresetTapMode.Disabled, resolvePresetTapMode(presetValid = false, canRecall = false, canEdit = false))
    }

    @Test
    fun presetTileCopyStacksPanAndTiltSoNeitherIsEllipsized() {
        val saved = presetTileCopy(slot = 2, preset = Preset(valid = true, pan = 165.0, tilt = -30.0, name = ""))
        assertEquals("Preset 3", saved.title)
        assertEquals("+165°\n−30°", saved.detail)
        assertEquals("Preset 3, pan +165.0°, tilt −30.0°", saved.spokenDescription)

        val named = presetTileCopy(slot = 0, preset = Preset(valid = true, pan = 0.0, tilt = 12.4, name = "Desk"))
        assertEquals("Desk", named.title)
        assertEquals("+0°\n+12°", named.detail)
        assertEquals("Preset 1, Desk, pan +0.0°, tilt +12.4°", named.spokenDescription)

        val empty = presetTileCopy(slot = 7, preset = Preset())
        assertEquals(PresetTileCopy(title = "Empty", detail = " ", spokenDescription = "Preset 8, empty"), empty)
    }

    @Test
    fun resolvePresetColumnsForPanelSwitchesToTwoColumnsOnNarrowOrLargeFontPanels() {
        // 316 dp leaves (316 - 70) / 4 - 20 = 41.5 dp per tile line; "-170°" needs about 31.7 dp x 1.29 = 40.9 dp.
        assertEquals(4, resolvePresetColumnsForPanel(panelWidthDp = 316.dp, fontScale = 1.29f))
        assertEquals(4, resolvePresetColumnsForPanel(panelWidthDp = 360.dp, fontScale = 1.29f))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = 315.dp, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = 300.dp, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = 360.dp, fontScale = LARGE_FONT_SCALE_THRESHOLD))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = 500.dp, fontScale = 2.0f))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = Dp.Unspecified, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = Dp.Infinity, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = 360.dp, fontScale = Float.NaN))
        assertEquals(2, resolvePresetColumnsForPanel(panelWidthDp = 360.dp, fontScale = Float.POSITIVE_INFINITY))
    }

    @Test
    fun resolvePresetColumnsSwitchesToTwoColumnsOnNarrowOrLargeFontWindows() {
        assertEquals(4, resolvePresetColumns(windowWidthDp = 356.dp, fontScale = 1.0f))
        assertEquals(4, resolvePresetColumns(windowWidthDp = 412.dp, fontScale = 1.29f))
        assertEquals(2, resolvePresetColumns(windowWidthDp = 355.dp, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumns(windowWidthDp = 340.dp, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumns(windowWidthDp = 412.dp, fontScale = LARGE_FONT_SCALE_THRESHOLD))
        assertEquals(2, resolvePresetColumns(windowWidthDp = 840.dp, fontScale = 2.0f))
        assertEquals(2, resolvePresetColumns(windowWidthDp = Dp.Unspecified, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumns(windowWidthDp = Dp.Infinity, fontScale = 1.0f))
        assertEquals(2, resolvePresetColumns(windowWidthDp = 412.dp, fontScale = Float.NaN))
        assertEquals(2, resolvePresetColumns(windowWidthDp = 412.dp, fontScale = Float.POSITIVE_INFINITY))
    }

    @Test
    fun presetEditAvailabilityToDialogPolicyMapsAllStates() {
        assertEquals(5, PresetEditAvailability.entries.size)
        assertEquals(
            PresetDialogPolicy(
                guidance = "Connecting to the camera…",
                textFieldEnabled = false,
                canSave = false,
                canClear = false,
            ),
            PresetEditAvailability.Connecting.toDialogPolicy(),
        )
        assertEquals(
            PresetDialogPolicy(
                guidance = "Firmware 1.1.0 or newer is required to save or clear presets.",
                textFieldEnabled = false,
                canSave = false,
                canClear = false,
            ),
            PresetEditAvailability.UnsupportedFirmware.toDialogPolicy(),
        )
        assertEquals(
            PresetDialogPolicy(
                guidance = "Camera offline. Reconnect to save or clear presets.",
                textFieldEnabled = false,
                canSave = false,
                canClear = false,
            ),
            PresetEditAvailability.Offline.toDialogPolicy(),
        )
        assertEquals(
            PresetDialogPolicy(
                guidance = "To save, the head must be referenced and at rest.",
                textFieldEnabled = true,
                canSave = false,
                canClear = true,
            ),
            PresetEditAvailability.NeedsReferenceOrRest.toDialogPolicy(),
        )
        assertEquals(
            PresetDialogPolicy(
                guidance = "Save where the head points now.",
                textFieldEnabled = true,
                canSave = true,
                canClear = true,
            ),
            PresetEditAvailability.Ready.toDialogPolicy(),
        )
    }
}
