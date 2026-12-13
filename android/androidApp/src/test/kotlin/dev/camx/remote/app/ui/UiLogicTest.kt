package dev.camx.remote.app.ui

import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.Preset
import dev.camx.remote.session.Link
import dev.camx.remote.session.SessionState
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiLogicTest {
    private val device = FoundDevice(
        key = "a1b2c3d4e5f6",
        name = "camx-desk",
        host = "192.168.1.40",
        port = 80,
        firmware = "camx-mini-1.3.0",
        lastSeenMs = 500L,
    )

    private fun withLocale(locale: Locale, block: () -> Unit) {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(locale)
            block()
        } finally {
            Locale.setDefault(original)
        }
    }

    private fun state(
        apiMinor: Int = 1,
        armed: Boolean = false,
        referenced: Boolean = false,
        stopped: Boolean = false,
        moving: Boolean = false,
        jogging: Boolean = false,
        fault: String = "ok",
        presets: List<Preset> = emptyList(),
    ): DeviceState = DeviceState(
        apiMinor = apiMinor,
        epoch = 5L,
        seq = 2L,
        armed = armed,
        referenced = referenced,
        stopped = stopped,
        moving = moving,
        jogging = jogging,
        fault = fault,
        motion = MotionScales(speed = 0.75),
        axes = listOf(
            Axis(degrees = 10.0, minimum = -170.0, maximum = 170.0, speed = 40.0),
            Axis(degrees = -2.5, minimum = -30.0, maximum = 50.0, speed = 20.0),
        ),
        presets = presets,
    )

    @Test
    fun formattersAreIdenticalUnderLocaleUsAndLocaleGermany() {
        for (locale in listOf(Locale.US, Locale.GERMANY)) {
            withLocale(locale) {
                assertEquals("+0.0°", formatDegrees(0.0), "locale=$locale")
                assertEquals("+0.0°", formatDegrees(-0.0), "locale=$locale")
                assertEquals("+0.0°", formatDegrees(-0.01), "locale=$locale")
                assertEquals("\u221212.5°", formatDegrees(-12.5), "locale=$locale")
                assertEquals(UNKNOWN_READOUT, formatDegrees(Double.NaN), "locale=$locale")
                assertEquals(UNKNOWN_READOUT, formatDegrees(Double.POSITIVE_INFINITY), "locale=$locale")
                assertEquals(UNKNOWN_READOUT, formatDegrees(Double.NEGATIVE_INFINITY), "locale=$locale")

                assertEquals("0.00", formatAngleInput(-0.0), "locale=$locale")
                assertEquals("-5.25", formatAngleInput(-5.25), "locale=$locale")
                assertEquals("0.00", formatAngleInput(Double.NaN), "locale=$locale")
                assertEquals("0.00", formatAngleInput(Double.NEGATIVE_INFINITY), "locale=$locale")

                assertEquals("0.0", formatEtaSeconds(-0.0), "locale=$locale")
                assertEquals("2.4", formatEtaSeconds(2.36), "locale=$locale")
                assertEquals("0.0", formatEtaSeconds(Double.NaN), "locale=$locale")

                assertEquals("0.0°/s", formatDegPerSecond(-0.0), "locale=$locale")
                assertEquals("30.0°/s", formatDegPerSecond(30.0), "locale=$locale")
                assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.NaN), "locale=$locale")
                assertEquals(UNKNOWN_READOUT, formatDegPerSecond(Double.POSITIVE_INFINITY), "locale=$locale")
            }
        }
    }

    @Test
    fun parseAngleInRangeHandlesLocaleSeparatorsBoundariesAndInvalidInputs() {
        assertEquals(-170.0, parseAngleInRange("-170", -170.0, 170.0))
        assertEquals(170.0, parseAngleInRange("+170.0", -170.0, 170.0))
        assertEquals(-12.75, parseAngleInRange(" -12,75 ", -30.0, 50.0))
        assertEquals(0.0, parseAngleInRange("0,0", -30.0, 50.0))
        assertNull(parseAngleInRange("-170.01", -170.0, 170.0))
        assertNull(parseAngleInRange("170.01", -170.0, 170.0))
        assertNull(parseAngleInRange("NaN", -170.0, 170.0))
        assertNull(parseAngleInRange("-Infinity", -170.0, 170.0))
        assertNull(parseAngleInRange("10", 50.0, -30.0))
        assertNull(parseAngleInRange("10", Double.NEGATIVE_INFINITY, 50.0))
    }

    @Test
    fun toRemoteUiModelComputesJogCapabilitiesAndHintsAcrossStates() {
        val unreferenced = toRemoteUiModel(
            device,
            SessionState(link = Link.Online, device = state(referenced = false, armed = false)),
        )
        assertFalse(unreferenced.canJog)
        assertEquals("Set the reference to begin", unreferenced.jogHint)
        assertFalse(unreferenced.canArm)
        assertTrue(unreferenced.canReference)
        assertFalse(unreferenced.canSavePreset)

        val readyToArm = toRemoteUiModel(
            device,
            SessionState(link = Link.Online, device = state(referenced = true, armed = false)),
        )
        assertFalse(readyToArm.canJog)
        assertEquals("Arm the motors to move", readyToArm.jogHint)
        assertTrue(readyToArm.canArm)
        assertTrue(readyToArm.canReference)
        assertTrue(readyToArm.canSavePreset)

        val foreignArmed = toRemoteUiModel(
            device,
            SessionState(link = Link.Online, device = state(referenced = true, armed = true), owned = false),
        )
        assertFalse(foreignArmed.canJog)
        assertEquals("Armed by another session.\nDisarm, then arm here.", foreignArmed.jogHint)
        assertFalse(foreignArmed.canCenter)
        assertTrue(foreignArmed.canDisarm)

        val stoppedLatched = toRemoteUiModel(
            device,
            SessionState(link = Link.Online, device = state(referenced = true, armed = true, stopped = true), owned = true),
        )
        assertFalse(stoppedLatched.canJog)
        assertEquals("STOP latched.\nDisarm, then set the reference.", stoppedLatched.jogHint)
        assertFalse(stoppedLatched.canCenter)
        assertTrue(stoppedLatched.canDisarm)

        val joggingOwned = toRemoteUiModel(
            device,
            SessionState(link = Link.Online, device = state(referenced = true, armed = true, jogging = true), owned = true),
        )
        assertTrue(joggingOwned.canJog)
        assertEquals("", joggingOwned.jogHint)
        assertFalse(joggingOwned.canSavePreset)
    }

    @Test
    fun toRemoteUiModelMapsFirmwareCodeFaultsAndFirmware100Gating() {
        val faultSamples = listOf(
            FirmwareCode.Busy to "Fault: busy",
            FirmwareCode.NotArmed to "Fault: not armed",
            FirmwareCode.NotReferenced to "Fault: not referenced",
            FirmwareCode.Stopped to "Fault: stopped",
            FirmwareCode.Stale to "Fault: stale",
            FirmwareCode.Range to "Fault: range",
            FirmwareCode.Invalid to "Fault: invalid",
            FirmwareCode.Storage to "Fault: storage",
            FirmwareCode.TimingFault to "Fault: timing fault",
            FirmwareCode.Unknown("thermal_limit") to "Fault: thermal limit",
        )
        for ((code, expectedBadge) in faultSamples) {
            val model = toRemoteUiModel(
                device,
                SessionState(link = Link.Online, device = state(fault = code.wireValue)),
            )
            assertTrue(
                StatusBadge(expectedBadge, Tone.Bad) in model.statusRow.badges,
                "expected $expectedBadge in ${model.statusRow.badges}",
            )
        }

        // Firmware 1.0.0 gates v1.1 speed and preset save/clear features off.
        val v100Model = toRemoteUiModel(
            device,
            SessionState(link = Link.Online, device = state(apiMinor = 0, referenced = true, armed = true), owned = true),
        )
        assertFalse(v100Model.supportsV11)
        assertFalse(v100Model.controls.canAdjustSpeed)
        assertFalse(v100Model.canSavePreset)
        assertFalse(v100Model.presets.supportsV11)
        assertEquals("Tap to recall", v100Model.presets.subtitle)
        assertTrue(v100Model.canJog)
        assertTrue(v100Model.canCenter)

        // Firmware 1.1.0 enables v1.1 speed and preset save/clear features.
        val v110Model = toRemoteUiModel(
            device,
            SessionState(link = Link.Online, device = state(apiMinor = 1, referenced = true, armed = true), owned = true),
        )
        assertTrue(v110Model.supportsV11)
        assertTrue(v110Model.controls.canAdjustSpeed)
        assertTrue(v110Model.canSavePreset)
        assertTrue(v110Model.presets.supportsV11)
        assertEquals("Tap to recall · hold to save or clear", v110Model.presets.subtitle)
    }
}
