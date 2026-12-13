package dev.camx.remote.app.ui

import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FormattersTest {
    private lateinit var originalLocale: Locale

    @BeforeTest
    fun saveLocale() {
        originalLocale = Locale.getDefault()
        // Exercise comma-decimal default locale to prove Locale.US invariance.
        Locale.setDefault(Locale.GERMANY)
    }

    @AfterTest
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    @Test
    fun formatDegrees_normalizesNegativeZeroAndUsesUnicodeMinus() {
        assertEquals("+0.0°", formatDegrees(0.0))
        assertEquals("+0.0°", formatDegrees(-0.0))
        assertEquals("+0.0°", formatDegrees(-0.04))
        assertEquals("+0°", formatDegrees(-0.4, decimals = 0))
        assertEquals("+12.5°", formatDegrees(12.5))
        assertEquals("\u221212.5°", formatDegrees(-12.5))
        assertEquals("\u2212170°", formatDegrees(-170.0, decimals = 0))
        assertEquals("+170°", formatDegrees(170.0, decimals = 0))
    }

    @Test
    fun formatDegrees_handlesNonFiniteExtremeValuesAndRejectsNegativeDecimals() {
        assertEquals("+10000.0°", formatDegrees(MAX_DISPLAY_DEGREES))
        assertEquals("\u221210000.0°", formatDegrees(-MAX_DISPLAY_DEGREES))
        assertEquals(UNKNOWN_READOUT, formatDegrees(MAX_DISPLAY_DEGREES + 0.1))
        assertEquals(UNKNOWN_READOUT, formatDegrees(-MAX_DISPLAY_DEGREES - 0.1))
        assertEquals(UNKNOWN_READOUT, formatDegrees(1e300))
        assertEquals(UNKNOWN_READOUT, formatDegrees(-1e300))
        assertEquals(UNKNOWN_READOUT, formatDegrees(Double.NaN))
        assertEquals(UNKNOWN_READOUT, formatDegrees(Double.POSITIVE_INFINITY))
        assertEquals(UNKNOWN_READOUT, formatDegrees(Double.NEGATIVE_INFINITY))
        assertFailsWith<IllegalArgumentException> { formatDegrees(1.0, decimals = -1) }
    }

    @Test
    fun formatAngleInput_usesAsciiMinusUsDecimalAndBoundsExtremeValues() {
        assertEquals("0.00", formatAngleInput(0.0))
        assertEquals("0.00", formatAngleInput(-0.0))
        assertEquals("0.00", formatAngleInput(-0.001))
        assertEquals("-12.35", formatAngleInput(-12.346))
        assertEquals("45.50", formatAngleInput(45.5))
        assertEquals("10000.00", formatAngleInput(MAX_DISPLAY_DEGREES))
        assertEquals("-10000.00", formatAngleInput(-MAX_DISPLAY_DEGREES))
        assertEquals("0.00", formatAngleInput(MAX_DISPLAY_DEGREES + 0.1))
        assertEquals("0.00", formatAngleInput(-MAX_DISPLAY_DEGREES - 0.1))
        assertEquals("0.00", formatAngleInput(1e300))
        assertEquals("0.00", formatAngleInput(-1e300))
        assertEquals("0.00", formatAngleInput(Double.NaN))
    }

    @Test
    fun formatEtaSeconds_usesUsDecimalAndClampsInvalidAndExtremeInputs() {
        assertEquals("0.0", formatEtaSeconds(0.0))
        assertEquals("0.0", formatEtaSeconds(-0.0))
        assertEquals("0.0", formatEtaSeconds(-3.2))
        assertEquals("1.3", formatEtaSeconds(1.26))
        assertEquals("9999.9", formatEtaSeconds(MAX_DISPLAY_ETA_SECONDS))
        assertEquals("9999.9", formatEtaSeconds(10_000.0))
        assertEquals("9999.9", formatEtaSeconds(1e300))
        assertEquals("0.0", formatEtaSeconds(-1e300))
        assertEquals("0.0", formatEtaSeconds(Double.NaN))
        assertEquals("0.0", formatEtaSeconds(Double.POSITIVE_INFINITY))
        assertEquals("0.0", formatEtaSeconds(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun formatDegPerSecond_guardsNonFiniteExtremeValuesAndUsesUsDecimal() {
        assertEquals("0.0°/s", formatDegPerSecond(0.0))
        assertEquals("0.0°/s", formatDegPerSecond(-0.0))
        assertEquals("45.3°/s", formatDegPerSecond(45.26))
        assertEquals("10000.0°/s", formatDegPerSecond(MAX_DISPLAY_SPEED_DEG_PER_S))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(MAX_DISPLAY_SPEED_DEG_PER_S + 0.1))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(-MAX_DISPLAY_SPEED_DEG_PER_S - 0.1))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(1e300))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(-1e300))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.NaN))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.POSITIVE_INFINITY))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun parseAngleInRange_acceptsDotCommaAndUnicodeMinusAndRejectsInvalidOrOutOfRange() {
        assertEquals(0.0, parseAngleInRange("0", -170.0, 170.0))
        assertEquals(12.5, parseAngleInRange(" 12,5 ", -30.0, 50.0))
        assertEquals(-30.0, parseAngleInRange("-30.0", -30.0, 50.0))
        assertEquals(-30.0, parseAngleInRange("${UNICODE_MINUS}30.0", -30.0, 50.0))
        assertEquals(-12.5, parseAngleInRange("\u221212.5", -170.0, 170.0))
        assertEquals(-12.5, parseAngleInRange("\u221212,5", -170.0, 170.0))
        assertEquals(-12.5, parseAngleInRange(" ${UNICODE_MINUS}12,5 ", -30.0, 50.0))
        assertEquals(50.0, parseAngleInRange("50", -30.0, 50.0))
        assertNull(parseAngleInRange("-30.1", -30.0, 50.0))
        assertNull(parseAngleInRange("${UNICODE_MINUS}30.1", -30.0, 50.0))
        assertNull(parseAngleInRange("\u2212200", -170.0, 170.0))
        assertNull(parseAngleInRange("${UNICODE_MINUS}${UNICODE_MINUS}10", -30.0, 50.0))
        assertNull(parseAngleInRange("${UNICODE_MINUS}Infinity", -170.0, 170.0))
        assertNull(parseAngleInRange("50.1", -30.0, 50.0))
        assertNull(parseAngleInRange("NaN", -170.0, 170.0))
        assertNull(parseAngleInRange("Infinity", -170.0, 170.0))
        assertNull(parseAngleInRange("", -170.0, 170.0))
        assertNull(parseAngleInRange("abc", -170.0, 170.0))
        assertNull(parseAngleInRange("0", 50.0, -30.0))
        assertNull(parseAngleInRange("0", Double.NaN, 50.0))
    }

    @Test
    fun speedScalePercent_clampsToProtocolRangeAndFallsBackOnNonFinite() {
        assertEquals(5, speedScalePercent(SPEED_SCALE_MIN))
        assertEquals(50, speedScalePercent(0.5))
        assertEquals(12, speedScalePercent(0.124))
        assertEquals(13, speedScalePercent(0.126))
        assertEquals(100, speedScalePercent(SPEED_SCALE_MAX))
        assertEquals(5, speedScalePercent(-1e300))
        assertEquals(100, speedScalePercent(1e300))
        assertEquals(100, speedScalePercent(Double.NaN))
        assertEquals(100, speedScalePercent(Double.POSITIVE_INFINITY))
        assertEquals(100, speedScalePercent(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun formatSpeedPercent_clampsToProtocolRangeAndGuardsNonFinite() {
        assertEquals("5 %", formatSpeedPercent(SPEED_SCALE_MIN))
        assertEquals("50 %", formatSpeedPercent(0.5))
        assertEquals("75 %", formatSpeedPercent(0.75))
        assertEquals("100 %", formatSpeedPercent(SPEED_SCALE_MAX))
        assertEquals("12 %", formatSpeedPercent(0.124))
        assertEquals("13 %", formatSpeedPercent(0.126))

        // Extreme LAN values clamp cleanly to the protocol scale bounds.
        assertEquals("5 %", formatSpeedPercent(0.0))
        assertEquals("5 %", formatSpeedPercent(-5.0))
        assertEquals("5 %", formatSpeedPercent(-1e308))
        assertEquals("100 %", formatSpeedPercent(5.0))
        assertEquals("100 %", formatSpeedPercent(1e308))

        assertEquals(UNKNOWN_READOUT, formatSpeedPercent(Double.NaN))
        assertEquals(UNKNOWN_READOUT, formatSpeedPercent(Double.POSITIVE_INFINITY))
        assertEquals(UNKNOWN_READOUT, formatSpeedPercent(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun formatFullPadSpeedSummary_clampsScaleGuardsZeroOrNonFiniteAndUsesUsDecimals() {
        assertEquals(
            "Full pad: pan 30.0°/s · tilt 20.0°/s",
            formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = 0.5),
        )
        assertEquals(
            "Full pad: pan 22.6°/s · tilt 15.3°/s",
            formatFullPadSpeedSummary(panMaxSpeed = 45.2, tiltMaxSpeed = 30.6, scale = 0.5),
        )

        // Clamps extreme finite LAN speed scales without overflowing or emitting huge numbers.
        assertEquals(
            "Full pad: pan 60.0°/s · tilt 40.0°/s",
            formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = 5.0),
        )
        assertEquals(
            "Full pad: pan 60.0°/s · tilt 40.0°/s",
            formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = 1e308),
        )
        assertEquals(
            "Full pad: pan 3.0°/s · tilt 2.0°/s",
            formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = 0.0),
        )
        assertEquals(
            "Full pad: pan 3.0°/s · tilt 2.0°/s",
            formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = -1e308),
        )

        // Axis speeds at the display ceiling remain formatted; extreme finite LAN values omit the summary.
        assertEquals(
            "Full pad: pan 10000.0°/s · tilt 10000.0°/s",
            formatFullPadSpeedSummary(
                panMaxSpeed = MAX_DISPLAY_SPEED_DEG_PER_S,
                tiltMaxSpeed = MAX_DISPLAY_SPEED_DEG_PER_S,
                scale = SPEED_SCALE_MAX,
            ),
        )
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = MAX_DISPLAY_SPEED_DEG_PER_S + 0.1, tiltMaxSpeed = 40.0, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = MAX_DISPLAY_SPEED_DEG_PER_S + 0.1, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 1e300, tiltMaxSpeed = 40.0, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 1e300, scale = 0.5))

        // Zero, negative, or non-finite inputs omit the summary.
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 0.0, tiltMaxSpeed = 40.0, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 0.0, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = -10.0, tiltMaxSpeed = 40.0, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = -10.0, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = Double.NaN, tiltMaxSpeed = 40.0, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = Double.POSITIVE_INFINITY, scale = 0.5))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = Double.NaN))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = Double.POSITIVE_INFINITY))
        assertNull(formatFullPadSpeedSummary(panMaxSpeed = 60.0, tiltMaxSpeed = 40.0, scale = Double.NEGATIVE_INFINITY))
    }
}
