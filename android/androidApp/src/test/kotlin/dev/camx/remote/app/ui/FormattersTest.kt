package dev.camx.remote.app.ui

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
    fun formatDegrees_handlesNonFiniteAndRejectsNegativeDecimals() {
        assertEquals(UNKNOWN_READOUT, formatDegrees(Double.NaN))
        assertEquals(UNKNOWN_READOUT, formatDegrees(Double.POSITIVE_INFINITY))
        assertEquals(UNKNOWN_READOUT, formatDegrees(Double.NEGATIVE_INFINITY))
        assertFailsWith<IllegalArgumentException> { formatDegrees(1.0, decimals = -1) }
    }

    @Test
    fun formatAngleInput_usesAsciiMinusAndUsDecimal() {
        assertEquals("0.00", formatAngleInput(0.0))
        assertEquals("0.00", formatAngleInput(-0.0))
        assertEquals("0.00", formatAngleInput(-0.001))
        assertEquals("-12.35", formatAngleInput(-12.346))
        assertEquals("45.50", formatAngleInput(45.5))
        assertEquals("0.00", formatAngleInput(Double.NaN))
    }

    @Test
    fun formatEtaSeconds_usesUsDecimalAndClampsInvalidInputs() {
        assertEquals("0.0", formatEtaSeconds(0.0))
        assertEquals("0.0", formatEtaSeconds(-0.0))
        assertEquals("0.0", formatEtaSeconds(-3.2))
        assertEquals("1.3", formatEtaSeconds(1.26))
        assertEquals("0.0", formatEtaSeconds(Double.NaN))
        assertEquals("0.0", formatEtaSeconds(Double.POSITIVE_INFINITY))
    }

    @Test
    fun formatDegPerSecond_guardsNonFiniteAndUsesUsDecimal() {
        assertEquals("0.0°/s", formatDegPerSecond(0.0))
        assertEquals("0.0°/s", formatDegPerSecond(-0.0))
        assertEquals("45.3°/s", formatDegPerSecond(45.26))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.NaN))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.POSITIVE_INFINITY))
        assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun parseAngleInRange_acceptsDotAndCommaAndRejectsInvalidOrOutOfRange() {
        assertEquals(0.0, parseAngleInRange("0", -170.0, 170.0))
        assertEquals(12.5, parseAngleInRange(" 12,5 ", -30.0, 50.0))
        assertEquals(-30.0, parseAngleInRange("-30.0", -30.0, 50.0))
        assertEquals(50.0, parseAngleInRange("50", -30.0, 50.0))
        assertNull(parseAngleInRange("-30.1", -30.0, 50.0))
        assertNull(parseAngleInRange("50.1", -30.0, 50.0))
        assertNull(parseAngleInRange("NaN", -170.0, 170.0))
        assertNull(parseAngleInRange("Infinity", -170.0, 170.0))
        assertNull(parseAngleInRange("", -170.0, 170.0))
        assertNull(parseAngleInRange("abc", -170.0, 170.0))
        assertNull(parseAngleInRange("0", 50.0, -30.0))
        assertNull(parseAngleInRange("0", Double.NaN, 50.0))
    }
}
