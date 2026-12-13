package dev.camx.remote.app.ui

import androidx.compose.runtime.saveable.SaverScope
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
}
