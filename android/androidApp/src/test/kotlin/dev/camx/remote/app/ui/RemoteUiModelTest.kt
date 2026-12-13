package dev.camx.remote.app.ui

import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.Pose
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.session.Link
import dev.camx.remote.session.SessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteUiModelTest {
    private val sampleDevice = FoundDevice(
        key = "a1b2c30de5f6",
        name = "camx-studio",
        host = "192.168.1.40",
        port = 80,
        firmware = "camx-mini-1.3.0",
        lastSeenMs = 1_000L,
    )

    private fun deviceState(
        apiMinor: Int = 1,
        epoch: Long = 10L,
        seq: Long = 1L,
        armed: Boolean = false,
        referenced: Boolean = false,
        stopped: Boolean = false,
        moving: Boolean = false,
        jogging: Boolean = false,
        fault: String = "ok",
        storageOk: Boolean = true,
        settingsDirty: Boolean = false,
        eta: Double = 0.0,
        speedScale: Double = 1.0,
        panDegrees: Double = 15.0,
        tiltDegrees: Double = -5.0,
        panSpeed: Double = 60.0,
        tiltSpeed: Double = 40.0,
        lastPose: Pose = Pose(),
        presets: List<Preset> = emptyList(),
    ): DeviceState = DeviceState(
        apiMinor = apiMinor,
        epoch = epoch,
        seq = seq,
        armed = armed,
        referenced = referenced,
        stopped = stopped,
        moving = moving,
        jogging = jogging,
        fault = fault,
        storageOk = storageOk,
        settingsDirty = settingsDirty,
        eta = eta,
        motion = MotionScales(speed = speedScale),
        axes = listOf(
            Axis(degrees = panDegrees, minimum = -170.0, maximum = 170.0, speed = panSpeed),
            Axis(degrees = tiltDegrees, minimum = -30.0, maximum = 50.0, speed = tiltSpeed),
        ),
        lastPose = lastPose,
        presets = presets,
    )

    @Test
    fun connectingAndUnauthorizedStatesDisableControlsAndReportHints() {
        val connecting = toRemoteUiModel(sampleDevice, SessionState(link = Link.Connecting))
        assertEquals("camx-studio", connecting.topBar.title)
        assertEquals("192.168.1.40 · Connecting", connecting.topBar.subtitle)
        assertTrue(connecting.topBar.showProgress)
        assertFalse(connecting.showUnauthorizedBanner)
        assertFalse(connecting.canJog)
        assertEquals("Connecting…", connecting.jogHint)
        assertTrue(connecting.statusRow.isEmpty)
        assertNull(connecting.readout.panDegrees)
        assertEquals(UNKNOWN_READOUT, connecting.readout.panReadout)
        assertFalse(connecting.presets.canRecallPreset)
        assertFalse(connecting.presets.canEditPreset)

        val unauthorized = toRemoteUiModel(sampleDevice, SessionState(link = Link.Unauthorized))
        assertTrue(unauthorized.showUnauthorizedBanner)
        assertEquals("192.168.1.40 · Token refused", unauthorized.topBar.subtitle)
        assertEquals("Enter the API token to connect", unauthorized.jogHint)

        val offline = toRemoteUiModel(sampleDevice, SessionState(link = Link.Offline, device = deviceState(armed = true, referenced = true)))
        assertEquals("192.168.1.40 · Offline", offline.topBar.subtitle)
        assertEquals("Camera offline", offline.jogHint)
        assertFalse(offline.canJog)
        assertFalse(offline.canArm)
        assertFalse(offline.canDisarm)
        assertFalse(offline.presets.canRecallPreset)
        assertFalse(offline.presets.canEditPreset)
    }

    @Test
    fun onlineOwnedArmedV11EnablesJogCenterDisarmAndPresetSave() {
        val state = deviceState(
            apiMinor = 1,
            armed = true,
            referenced = true,
            speedScale = 0.5,
        )
        val model = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = state, owned = true),
        )

        assertTrue(model.canJog)
        assertEquals("", model.jogHint)
        assertFalse(model.canArm)
        assertTrue(model.canDisarm)
        assertFalse(model.canReference)
        assertTrue(model.canCenter)
        assertTrue(model.canSavePreset)
        assertTrue(model.supportsV11)
        assertTrue(model.presets.canRecallPreset)
        assertTrue(model.presets.canEditPreset)
        assertTrue(model.controls.canAdjustSpeed)
        assertEquals("50 %", model.controls.speedPercentLabel)
        assertEquals("Full pad: pan 30.0°/s · tilt 20.0°/s", model.controls.fullPadSpeedSummary)
        assertEquals(
            SpeedControlState(
                canAdjustSpeed = true,
                speedScale = 0.5,
                speedPercentLabel = "50 %",
                panMaxSpeed = 60.0,
                tiltMaxSpeed = 40.0,
                fullPadSpeedSummary = "Full pad: pan 30.0°/s · tilt 20.0°/s",
            ),
            model.controls.speed,
        )
        assertEquals("+15.0°", model.readout.panReadout)
        assertEquals("\u22125.0°", model.readout.tiltReadout)
    }

    @Test
    fun firmwareV10DisablesV11SpeedAndPresetEditWhilePreservingRecallGating() {
        val disarmedState = deviceState(apiMinor = 0, armed = false, referenced = true)
        val disarmedModel = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = disarmedState, owned = false),
        )

        assertFalse(disarmedModel.supportsV11)
        assertFalse(disarmedModel.controls.supportsV11)
        assertFalse(disarmedModel.controls.canAdjustSpeed)
        assertFalse(disarmedModel.canSavePreset)
        assertFalse(disarmedModel.presets.supportsV11)
        assertFalse(disarmedModel.presets.canEditPreset)
        assertFalse(disarmedModel.presets.canRecallPreset)
        assertEquals("Tap to recall", disarmedModel.presets.subtitle)
        assertTrue(disarmedModel.canArm)
        assertTrue(disarmedModel.canReference)

        val armedOwnedV10 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(apiMinor = 0, armed = true, referenced = true), owned = true),
        )
        assertTrue(armedOwnedV10.presets.canRecallPreset)
        assertFalse(armedOwnedV10.presets.canEditPreset)
        assertFalse(armedOwnedV10.canSavePreset)
    }

    @Test
    fun presetsUiStateGatesRecallAndEditIndependentlyAndSkipsAcrossJoggingTransitions() {
        val disarmedOnlineV11 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = false, referenced = true), owned = false),
        )
        assertFalse(disarmedOnlineV11.presets.canRecallPreset)
        assertTrue(disarmedOnlineV11.presets.canEditPreset)

        val foreignArmedV11 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true), owned = false),
        )
        assertFalse(foreignArmedV11.presets.canRecallPreset)
        assertTrue(foreignArmedV11.presets.canEditPreset)

        val stoppedV11 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, stopped = true), owned = true),
        )
        assertFalse(stoppedV11.presets.canRecallPreset)
        assertTrue(stoppedV11.presets.canEditPreset)

        val movingV11 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, moving = true), owned = true),
        )
        assertFalse(movingV11.presets.canRecallPreset)
        assertTrue(movingV11.presets.canEditPreset)

        // Starting/stopping a jog toggles RemoteUiModel.canSavePreset (for PresetDialog) without changing PresetsUiState.
        val atRest = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, jogging = false), owned = true),
        )
        val jogging = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, jogging = true), owned = true),
        )
        assertTrue(atRest.canSavePreset)
        assertFalse(jogging.canSavePreset)
        assertEquals(atRest.presets, jogging.presets)
        assertEquals(atRest.presets.hashCode(), jogging.presets.hashCode())
    }

    @Test
    fun speedControlStateClampsExtremeSpeedScales() {
        val belowMin = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(speedScale = 0.001)),
        ).controls.speed
        assertEquals(SPEED_SCALE_MIN, belowMin.speedScale)
        assertEquals("5 %", belowMin.speedPercentLabel)
        assertEquals("Full pad: pan 3.0°/s · tilt 2.0°/s", belowMin.fullPadSpeedSummary)

        val aboveMax = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(speedScale = 2.5)),
        ).controls.speed
        assertEquals(SPEED_SCALE_MAX, aboveMax.speedScale)
        assertEquals("100 %", aboveMax.speedPercentLabel)
        assertEquals("Full pad: pan 60.0°/s · tilt 40.0°/s", aboveMax.fullPadSpeedSummary)

        val missingAxisSpeeds = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(panSpeed = 0.0, tiltSpeed = 40.0)),
        ).controls.speed
        assertNull(missingAxisSpeeds.fullPadSpeedSummary)

        val zeroTiltSpeed = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(panSpeed = 60.0, tiltSpeed = 0.0)),
        ).controls.speed
        assertNull(zeroTiltSpeed.fullPadSpeedSummary)

        val zeroBothSpeeds = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(panSpeed = 0.0, tiltSpeed = 0.0)),
        ).controls.speed
        assertNull(zeroBothSpeeds.fullPadSpeedSummary)
    }

    @Test
    fun remoteRouteStateDeduplicatesSeqOnlyHeartbeatsAndCapturesReferenceDialog() {
        val pose = Pose(valid = true, pan = 12.0, tilt = -4.0)
        val session1 = SessionState(
            link = Link.Online,
            owned = true,
            device = deviceState(seq = 10L, armed = true, referenced = true, lastPose = pose),
        )
        val session2 = SessionState(
            link = Link.Online,
            owned = true,
            device = deviceState(seq = 11L, armed = true, referenced = true, lastPose = pose),
        )
        val route1 = toRemoteRouteState(sampleDevice, session1)
        val route2 = toRemoteRouteState(sampleDevice, session2)

        assertEquals(route1, route2)
        assertEquals(route1.hashCode(), route2.hashCode())

        val referenceDialog = assertNotNull(route1.referenceDialog)
        assertEquals(pose, referenceDialog.lastPose)
        assertEquals(15.0, referenceDialog.panAxis.degrees)
        assertEquals(-5.0, referenceDialog.tiltAxis.degrees)

        val movedRoute = toRemoteRouteState(
            sampleDevice,
            SessionState(
                link = Link.Online,
                owned = true,
                device = deviceState(seq = 12L, armed = true, referenced = true, panDegrees = 20.0, lastPose = pose),
            ),
        )
        assertNotEquals(route1, movedRoute)

        val connectingRoute = toRemoteRouteState(sampleDevice, SessionState(link = Link.Connecting))
        assertNull(connectingRoute.referenceDialog)
    }

    @Test
    fun discoverUiStateDefensivelyCopiesDevicesAndComparesStructurally() {
        val mutable = mutableListOf(sampleDevice)
        val first = DiscoverUiState(devices = mutable, discoveryError = null)
        mutable.clear()
        assertEquals(1, first.devices.size)
        assertEquals(sampleDevice, first.devices.single())

        val second = DiscoverUiState(devices = listOf(sampleDevice), discoveryError = null)
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())

        val withError = DiscoverUiState(devices = listOf(sampleDevice), discoveryError = "Discovery failed")
        assertNotEquals(first, withError)
        assertNotEquals(first, DiscoverUiState())
    }

    @Test
    fun stoppedTimingFaultAndStatusBadgesAreExhaustivelyMapped() {
        val timingFaultState = deviceState(
            armed = false,
            referenced = false,
            stopped = true,
            fault = "timing_fault",
            storageOk = false,
            settingsDirty = true,
        )
        val model = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = timingFaultState, owned = false),
        )

        assertFalse(model.canJog)
        assertTrue(model.jogHint.startsWith("Timing fault: position lost."))
        assertEquals(
            listOf(
                StatusBadge("Released", Tone.Neutral),
                StatusBadge("No reference", Tone.Warn),
                StatusBadge("STOP latched", Tone.Bad),
                StatusBadge("Fault: timing fault", Tone.Bad),
                StatusBadge("Storage error", Tone.Bad),
                StatusBadge("Unsaved until release", Tone.Warn),
            ),
            model.statusRow.badges,
        )

        val movingState = deviceState(armed = true, referenced = true, moving = true, eta = 2.34)
        val movingModel = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = movingState, owned = true),
        )
        assertTrue(movingModel.statusRow.badges.contains(StatusBadge("Moving · 2.3 s", Tone.Good)))
        assertFalse(movingModel.canCenter)
        assertFalse(movingModel.canSavePreset)
        assertFalse(movingModel.presets.canRecallPreset)
    }

    @Test
    fun presetsUiStateDefensivelyCopiesInputList() {
        val mutable = mutableListOf(Preset(valid = true, pan = 10.0, tilt = 5.0, name = "Desk"))
        val uiState = PresetsUiState(mutable)
        mutable.clear()
        assertEquals(1, uiState.items.size)
        assertEquals("Desk", uiState.items[0].name)
    }

    @Test
    fun computeDialFractionsHandlesDegenerateAndNonFiniteRangesSafely() {
        val normal = computeDialFractions(degrees = 0.0, min = -170.0, max = 170.0)
        assertEquals(0.5f, normal.current)
        assertEquals(0.5f, normal.zero)

        val unknownTilt = computeDialFractions(degrees = null, min = -30.0, max = 50.0)
        assertEquals(0.375f, unknownTilt.zero)
        assertEquals(0.375f, unknownTilt.current)

        val positiveRange = computeDialFractions(degrees = null, min = 10.0, max = 50.0)
        assertEquals(0f, positiveRange.zero)
        assertEquals(0f, positiveRange.current)

        val equalBounds = computeDialFractions(degrees = 10.0, min = 10.0, max = 10.0)
        assertEquals(0.5f, equalBounds.current)
        assertEquals(0.5f, equalBounds.zero)

        val invertedBounds = computeDialFractions(degrees = 0.0, min = 50.0, max = -30.0)
        assertEquals(0.5f, invertedBounds.current)
        assertEquals(0.5f, invertedBounds.zero)

        val nonFinite = computeDialFractions(degrees = Double.NaN, min = -170.0, max = 170.0)
        assertEquals(0.5f, nonFinite.current)
        assertEquals(0.5f, nonFinite.zero)
    }

    @Test
    fun jogCapabilitiesAndHintsCoverAllOnlineDeviceStates() {
        val unreferenced = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = false, armed = false)),
        )
        assertFalse(unreferenced.canJog)
        assertEquals("Set the reference to begin", unreferenced.jogHint)
        assertFalse(unreferenced.canArm)
        assertTrue(unreferenced.canReference)
        assertFalse(unreferenced.canSavePreset)

        val readyToArm = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = false)),
        )
        assertFalse(readyToArm.canJog)
        assertEquals("Arm the motors to move", readyToArm.jogHint)
        assertTrue(readyToArm.canArm)
        assertTrue(readyToArm.canReference)
        assertTrue(readyToArm.canSavePreset)

        val foreignArmed = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = true), owned = false),
        )
        assertFalse(foreignArmed.canJog)
        assertEquals("Armed by another session.\nDisarm, then arm here.", foreignArmed.jogHint)
        assertFalse(foreignArmed.canCenter)
        assertTrue(foreignArmed.canDisarm)

        val stoppedLatched = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = true, stopped = true), owned = true),
        )
        assertFalse(stoppedLatched.canJog)
        assertEquals("STOP latched.\nDisarm, then set the reference.", stoppedLatched.jogHint)
        assertFalse(stoppedLatched.canCenter)
        assertTrue(stoppedLatched.canDisarm)

        val joggingOwned = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = true, jogging = true), owned = true),
        )
        assertTrue(joggingOwned.canJog)
        assertEquals("", joggingOwned.jogHint)
        assertFalse(joggingOwned.canSavePreset)
    }

    @Test
    fun faultBadgesCoverEveryFirmwareCode() {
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
                sampleDevice,
                SessionState(link = Link.Online, device = deviceState(fault = code.wireValue)),
            )
            assertTrue(
                StatusBadge(expectedBadge, Tone.Bad) in model.statusRow.badges,
                "expected $expectedBadge in ${model.statusRow.badges}",
            )
        }
    }

    @Test
    fun statusRowStateDefensivelyCopiesBadgesAndComparesStructurally() {
        val mutable = mutableListOf(StatusBadge("Armed", Tone.Good))
        val first = StatusRowState(mutable)
        mutable.clear()
        assertFalse(first.isEmpty)
        assertEquals(listOf(StatusBadge("Armed", Tone.Good)), first.badges)

        val second = StatusRowState(listOf(StatusBadge("Armed", Tone.Good)))
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals(first.toString(), second.toString())

        val empty = StatusRowState(emptyList())
        assertTrue(empty.isEmpty)
        assertNotEquals(first, empty)
    }

    @Test
    fun motionBadgeOmitsEtaAtOrBelowThresholdAndShowsProgressOnPendingOpAndNullOnlineDevice() {
        val movingZeroEta = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, moving = true, eta = 0.0), owned = true),
        )
        assertTrue(StatusBadge("Moving", Tone.Good) in movingZeroEta.statusRow.badges)

        val movingAtThreshold = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, moving = true, eta = 0.05), owned = true),
        )
        assertTrue(StatusBadge("Moving", Tone.Good) in movingAtThreshold.statusRow.badges)

        val movingAboveThreshold = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, moving = true, eta = 0.06), owned = true),
        )
        assertTrue(StatusBadge("Moving · 0.1 s", Tone.Good) in movingAboveThreshold.statusRow.badges)

        val onlinePending = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true), pendingOp = "arm"),
        )
        assertTrue(onlinePending.topBar.showProgress)

        val onlineIdle = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true), pendingOp = null),
        )
        assertFalse(onlineIdle.topBar.showProgress)

        val onlineWithoutDevice = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = null),
        )
        assertEquals("192.168.1.40 · Online", onlineWithoutDevice.topBar.subtitle)
        assertFalse(onlineWithoutDevice.topBar.showProgress)
        assertFalse(onlineWithoutDevice.canJog)
        assertEquals("Connecting…", onlineWithoutDevice.jogHint)
        assertTrue(onlineWithoutDevice.statusRow.isEmpty)
        assertNull(onlineWithoutDevice.readout.panDegrees)
        assertEquals("Position unknown until referenced.", onlineWithoutDevice.readout.footnote)
        assertFalse(onlineWithoutDevice.canArm)
        assertFalse(onlineWithoutDevice.canDisarm)
        assertFalse(onlineWithoutDevice.canReference)
        assertFalse(onlineWithoutDevice.canCenter)
        assertFalse(onlineWithoutDevice.presets.canRecallPreset)
        assertFalse(onlineWithoutDevice.presets.canEditPreset)
    }
}
