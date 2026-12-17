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
        panTarget: Double = 0.0,
        tiltTarget: Double = 0.0,
        panMin: Double = -170.0,
        panMax: Double = 170.0,
        tiltMin: Double = -30.0,
        tiltMax: Double = 50.0,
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
            Axis(degrees = panDegrees, target = panTarget, minimum = panMin, maximum = panMax, speed = panSpeed),
            Axis(degrees = tiltDegrees, target = tiltTarget, minimum = tiltMin, maximum = tiltMax, speed = tiltSpeed),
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
        assertFalse(connecting.jogPad.canJog)
        assertEquals("Connecting…", connecting.jogPad.jogHint)
        assertTrue(connecting.statusRow.isEmpty)
        assertNull(connecting.readout.panDegrees)
        assertEquals(UNKNOWN_READOUT, connecting.readout.panReadout)
        assertFalse(connecting.presets.canRecallPreset)
        assertFalse(connecting.presets.canEditPreset)
        assertEquals(PresetEditAvailability.Connecting, connecting.presetEditAvailability)

        val unauthorized = toRemoteUiModel(sampleDevice, SessionState(link = Link.Unauthorized))
        assertTrue(unauthorized.showUnauthorizedBanner)
        assertEquals("192.168.1.40 · Token refused", unauthorized.topBar.subtitle)
        assertEquals("Enter the API token to connect", unauthorized.jogPad.jogHint)
        assertEquals(PresetEditAvailability.Offline, unauthorized.presetEditAvailability)

        val offline = toRemoteUiModel(sampleDevice, SessionState(link = Link.Offline, device = deviceState(armed = true, referenced = true)))
        assertEquals("192.168.1.40 · Offline", offline.topBar.subtitle)
        assertEquals("Camera offline", offline.jogPad.jogHint)
        assertFalse(offline.jogPad.canJog)
        assertFalse(offline.controls.canArm)
        assertFalse(offline.controls.canDisarm)
        assertFalse(offline.presets.canRecallPreset)
        assertFalse(offline.presets.canEditPreset)
        assertEquals(PresetEditAvailability.Offline, offline.presetEditAvailability)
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

        assertTrue(model.jogPad.canJog)
        assertEquals("", model.jogPad.jogHint)
        assertFalse(model.controls.canArm)
        assertTrue(model.controls.canDisarm)
        assertFalse(model.controls.canReference)
        assertTrue(model.controls.canCenter)
        assertEquals(PresetEditAvailability.Ready, model.presetEditAvailability)
        assertTrue(model.controls.supportsV11)
        assertTrue(model.presets.canRecallPreset)
        assertTrue(model.presets.canEditPreset)
        assertTrue(model.controls.speed.canAdjustSpeed)
        assertEquals("50 %", model.controls.speed.speedPercentLabel)
        assertEquals("Full pad: pan 30.0°/s · tilt 20.0°/s", model.controls.speed.fullPadSpeedSummary)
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

        assertFalse(disarmedModel.controls.supportsV11)
        assertFalse(disarmedModel.controls.speed.canAdjustSpeed)
        assertEquals(PresetEditAvailability.UnsupportedFirmware, disarmedModel.presetEditAvailability)
        assertFalse(disarmedModel.presets.supportsV11)
        assertFalse(disarmedModel.presets.canEditPreset)
        assertFalse(disarmedModel.presets.canRecallPreset)
        assertEquals("Tap to recall", disarmedModel.presets.subtitle)
        assertTrue(disarmedModel.controls.canArm)
        assertTrue(disarmedModel.controls.canReference)

        val armedOwnedV10 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(apiMinor = 0, armed = true, referenced = true), owned = true),
        )
        assertTrue(armedOwnedV10.presets.canRecallPreset)
        assertFalse(armedOwnedV10.presets.canEditPreset)
        assertEquals(PresetEditAvailability.UnsupportedFirmware, armedOwnedV10.presetEditAvailability)

        val offlineV10 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Offline, device = deviceState(apiMinor = 0, armed = false, referenced = true)),
        )
        assertEquals(PresetEditAvailability.UnsupportedFirmware, offlineV10.presetEditAvailability)
    }

    @Test
    fun presetsUiStateGatesRecallAndEditIndependentlyAndSkipsAcrossJoggingTransitions() {
        val disarmedOnlineV11 = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = false, referenced = true), owned = false),
        )
        assertFalse(disarmedOnlineV11.presets.canRecallPreset)
        assertTrue(disarmedOnlineV11.presets.canEditPreset)
        assertEquals(PresetEditAvailability.Ready, disarmedOnlineV11.presetEditAvailability)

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
        assertEquals(PresetEditAvailability.NeedsReferenceOrRest, movingV11.presetEditAvailability)

        // Starting/stopping a jog toggles presetEditAvailability (for PresetDialog) without changing PresetsUiState.
        val atRest = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, jogging = false), owned = true),
        )
        val jogging = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(armed = true, referenced = true, jogging = true), owned = true),
        )
        assertEquals(PresetEditAvailability.Ready, atRest.presetEditAvailability)
        assertEquals(PresetEditAvailability.NeedsReferenceOrRest, jogging.presetEditAvailability)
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
        assertEquals(AxisLimits(minimum = -170.0, maximum = 170.0), referenceDialog.panLimits)
        assertEquals(AxisLimits(minimum = -30.0, maximum = 50.0), referenceDialog.tiltLimits)

        val movedRoute = toRemoteRouteState(
            sampleDevice,
            SessionState(
                link = Link.Online,
                owned = true,
                device = deviceState(
                    seq = 12L,
                    armed = true,
                    referenced = true,
                    panDegrees = 20.0,
                    tiltDegrees = 10.0,
                    panSpeed = 80.0,
                    tiltSpeed = 50.0,
                    lastPose = pose,
                ),
            ),
        )
        assertNotEquals(route1, movedRoute)
        assertEquals(route1.referenceDialog, movedRoute.referenceDialog)

        // When unreferenced, raw Axis angle changes must not invalidate RemoteRouteState.
        val unreferenced1 = toRemoteRouteState(
            sampleDevice,
            SessionState(
                link = Link.Online,
                device = deviceState(seq = 1L, referenced = false, panDegrees = 1.0, tiltDegrees = 2.0, lastPose = pose),
            ),
        )
        val unreferenced2 = toRemoteRouteState(
            sampleDevice,
            SessionState(
                link = Link.Online,
                device = deviceState(seq = 2L, referenced = false, panDegrees = 45.0, tiltDegrees = -12.0, lastPose = pose),
            ),
        )
        assertEquals(unreferenced1, unreferenced2)
        assertEquals(unreferenced1.hashCode(), unreferenced2.hashCode())

        val connectingRoute = toRemoteRouteState(sampleDevice, SessionState(link = Link.Connecting))
        assertNull(connectingRoute.referenceDialog)
    }

    @Test
    fun referenceDialogAxisLimitsStayStructurallyEqualWhenDegreesAndTargetChange() {
        val pose = Pose(valid = true, pan = 12.0, tilt = -4.0)
        val initial = toRemoteRouteState(
            sampleDevice,
            SessionState(
                link = Link.Online,
                device = deviceState(
                    referenced = true,
                    panDegrees = 5.0,
                    panTarget = 10.0,
                    tiltDegrees = -2.0,
                    tiltTarget = 4.0,
                    lastPose = pose,
                ),
            ),
        )
        val movedWithNewTargets = toRemoteRouteState(
            sampleDevice,
            SessionState(
                link = Link.Online,
                device = deviceState(
                    referenced = true,
                    panDegrees = -45.0,
                    panTarget = 90.0,
                    tiltDegrees = 25.0,
                    tiltTarget = -15.0,
                    lastPose = pose,
                ),
            ),
        )
        val changedLimits = toRemoteRouteState(
            sampleDevice,
            SessionState(
                link = Link.Online,
                device = deviceState(
                    referenced = true,
                    panDegrees = 5.0,
                    panTarget = 10.0,
                    panMin = -160.0,
                    panMax = 160.0,
                    tiltDegrees = -2.0,
                    tiltTarget = 4.0,
                    lastPose = pose,
                ),
            ),
        )

        val initialDialog = assertNotNull(initial.referenceDialog)
        val movedDialog = assertNotNull(movedWithNewTargets.referenceDialog)
        val changedLimitsDialog = assertNotNull(changedLimits.referenceDialog)
        assertEquals(initialDialog, movedDialog)
        assertEquals(initialDialog.hashCode(), movedDialog.hashCode())
        assertEquals(initialDialog.panLimits, movedDialog.panLimits)
        assertEquals(initialDialog.tiltLimits, movedDialog.tiltLimits)
        assertNotEquals(initialDialog, changedLimitsDialog)
        assertNotEquals(initialDialog.panLimits, changedLimitsDialog.panLimits)
    }

    @Test
    fun searchingHeaderNeverSuggestsAddingByIpWhileLocalNetworkIsBlocked() {
        val blocked = searchingHeaderCopy(count = 0, isSearching = false, localNetworkBlocked = true)
        assertEquals("Local network access off", blocked.status)
        assertFalse("by IP" in blocked.subtitle, blocked.subtitle)

        assertEquals(
            SearchingHeaderCopy("Discovery paused", "Broadcast discovery unavailable. Add the camera by IP below."),
            searchingHeaderCopy(count = 0, isSearching = false, localNetworkBlocked = false),
        )
        fun searching(count: Int) = searchingHeaderCopy(count, isSearching = true, localNetworkBlocked = false).status
        assertEquals("Searching for cameras…", searching(0))
        assertEquals("1 camera found", searching(1))
        assertEquals("3 cameras found", searching(3))
        assertEquals(DiscoverUiState(localNetworkBlocked = true), DiscoverUiState(localNetworkBlocked = true))
        assertNotEquals(DiscoverUiState(localNetworkBlocked = true), DiscoverUiState())
    }

    @Test
    fun tokenPromptTitleIsTheAddressTheTokenGoesToNotTheBeaconName() {
        // A spoofed beacon from .66 may call itself after the trusted address.
        val spoof = sampleDevice.copy(name = "camx-studio (192.168.1.40)", host = "192.168.1.66")
        assertEquals("API token for 192.168.1.66", tokenPromptTitle(spoof))
        assertEquals("API token for 192.168.1.66:8080", tokenPromptTitle(spoof.copy(port = 8080)))
        assertEquals(
            "Enter the API_TOKEN set in the firmware of \u201Ccamx-studio (192.168.1.40)\u201D. " +
                "It is stored on this phone only and sent only to this address.",
            tokenPromptText(spoof),
        )
    }

    @Test
    fun discoverDeviceItemProjectsDetailAndStripsVolatileLastSeenMs() {
        val fresh1 = toDiscoverDeviceItem(sampleDevice.copy(lastSeenMs = 1_000L), nowMs = 1_000L)
        val fresh2 = toDiscoverDeviceItem(sampleDevice.copy(lastSeenMs = 2_000L), nowMs = 2_000L)
        assertEquals(
            DiscoverDeviceItem(
                key = "a1b2c30de5f6",
                name = "camx-studio",
                detail = "192.168.1.40 · camx-mini-1.3.0",
                isManual = false,
                isFading = false,
            ),
            fresh1,
        )
        assertEquals(fresh1, fresh2)
        assertEquals(fresh1.hashCode(), fresh2.hashCode())

        val justBeforeFading = toDiscoverDeviceItem(sampleDevice.copy(lastSeenMs = 1_000L), nowMs = 1_000L + SIGNAL_FADING_MS - 1L)
        assertFalse(justBeforeFading.isFading)

        val atFadingThreshold = toDiscoverDeviceItem(sampleDevice.copy(lastSeenMs = 1_000L), nowMs = 1_000L + SIGNAL_FADING_MS)
        assertTrue(atFadingThreshold.isFading)

        val manual = toDiscoverDeviceItem(FoundDevice.manual("192.168.1.50", 8080), nowMs = 99_000L)
        assertEquals(
            DiscoverDeviceItem(
                key = "ip:192.168.1.50:8080",
                name = "192.168.1.50",
                detail = "192.168.1.50:8080 · saved, added by IP",
                isManual = true,
                isFading = false,
            ),
            manual,
        )

        val blankFirmware = toDiscoverDeviceItem(sampleDevice.copy(firmware = "", port = 8080), nowMs = 1_000L)
        assertEquals("192.168.1.40:8080", blankFirmware.detail)
    }

    @Test
    fun discoverUiStateDefensivelyCopiesDevicesAndComparesStructurally() {
        val sampleItem = toDiscoverDeviceItem(sampleDevice, nowMs = 1_000L)
        val mutable = mutableListOf(sampleItem)
        val first = DiscoverUiState(devices = mutable, discoveryError = null)
        mutable.clear()
        assertEquals(1, first.devices.size)
        assertEquals(sampleItem, first.devices.single())

        val second = DiscoverUiState(devices = listOf(sampleItem), discoveryError = null)
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())

        val withError = DiscoverUiState(devices = listOf(sampleItem), discoveryError = "Discovery failed")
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

        assertFalse(model.jogPad.canJog)
        assertTrue(model.jogPad.jogHint.startsWith("Timing fault: position lost."))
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
        assertFalse(movingModel.controls.canCenter)
        assertEquals(PresetEditAvailability.NeedsReferenceOrRest, movingModel.presetEditAvailability)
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

        val negativeRangeNull = computeDialFractions(degrees = null, min = -50.0, max = -10.0)
        assertEquals(1f, negativeRangeNull.zero)
        assertEquals(1f, negativeRangeNull.current)

        val negativeRangeMid = computeDialFractions(degrees = -30.0, min = -50.0, max = -10.0)
        assertEquals(0.5f, negativeRangeMid.current)
        assertEquals(1f, negativeRangeMid.zero)

        val belowMin = computeDialFractions(degrees = -200.0, min = -170.0, max = 170.0)
        assertEquals(0f, belowMin.current)
        assertEquals(0.5f, belowMin.zero)

        val aboveMax = computeDialFractions(degrees = 200.0, min = -170.0, max = 170.0)
        assertEquals(1f, aboveMax.current)
        assertEquals(0.5f, aboveMax.zero)

        val finiteSpanOverflow = computeDialFractions(degrees = 0.0, min = -1e308, max = 1e308)
        assertEquals(0.5f, finiteSpanOverflow.current)
        assertEquals(0.5f, finiteSpanOverflow.zero)

        val infiniteBounds = computeDialFractions(degrees = 0.0, min = Double.NEGATIVE_INFINITY, max = Double.POSITIVE_INFINITY)
        assertEquals(0.5f, infiniteBounds.current)
        assertEquals(0.5f, infiniteBounds.zero)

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
        assertFalse(unreferenced.jogPad.canJog)
        assertEquals("Set the reference to begin", unreferenced.jogPad.jogHint)
        assertFalse(unreferenced.controls.canArm)
        assertTrue(unreferenced.controls.canReference)
        assertEquals(PresetEditAvailability.NeedsReferenceOrRest, unreferenced.presetEditAvailability)

        val readyToArm = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = false)),
        )
        assertFalse(readyToArm.jogPad.canJog)
        assertEquals("Arm the motors to move", readyToArm.jogPad.jogHint)
        assertTrue(readyToArm.controls.canArm)
        assertTrue(readyToArm.controls.canReference)
        assertEquals(PresetEditAvailability.Ready, readyToArm.presetEditAvailability)

        val foreignArmed = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = true), owned = false),
        )
        assertFalse(foreignArmed.jogPad.canJog)
        assertEquals("Armed by another session.\nDisarm, then arm here.", foreignArmed.jogPad.jogHint)
        assertFalse(foreignArmed.controls.canCenter)
        assertTrue(foreignArmed.controls.canDisarm)

        val stoppedLatched = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = true, stopped = true), owned = true),
        )
        assertFalse(stoppedLatched.jogPad.canJog)
        assertEquals("STOP latched.\nDisarm, then set the reference.", stoppedLatched.jogPad.jogHint)
        assertFalse(stoppedLatched.controls.canCenter)
        assertTrue(stoppedLatched.controls.canDisarm)

        val joggingOwned = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = deviceState(referenced = true, armed = true, jogging = true), owned = true),
        )
        assertTrue(joggingOwned.jogPad.canJog)
        assertEquals("", joggingOwned.jogPad.jogHint)
        assertEquals(PresetEditAvailability.NeedsReferenceOrRest, joggingOwned.presetEditAvailability)
    }

    @Test
    fun firmwareStopStatesShowOneLatchBadgeAndTheRemainingRecoveryStep() {
        // Firmware stop() reports fault "stopped"; disarm keeps the latch and only reference clears it.
        fun model(armed: Boolean, referenced: Boolean, fault: String = "stopped") = toRemoteUiModel(
            sampleDevice,
            SessionState(
                link = Link.Online,
                device = deviceState(armed = armed, referenced = referenced, stopped = true, fault = fault),
                owned = false,
            ),
        )

        val armedStop = model(armed = true, referenced = true)
        assertEquals(
            listOf(
                StatusBadge("Armed", Tone.Good),
                StatusBadge("Referenced", Tone.Good),
                StatusBadge("STOP latched", Tone.Bad),
            ),
            armedStop.statusRow.badges,
        )
        assertEquals("STOP latched.\nDisarm, then set the reference.", armedStop.jogPad.jogHint)
        assertTrue(armedStop.controls.canDisarm)

        // STOP while released at rest keeps the reference, but Arm must stay unavailable until reference.
        val releasedAtRest = model(armed = false, referenced = true)
        assertEquals("STOP latched.\nSet the reference to clear it.", releasedAtRest.jogPad.jogHint)
        assertFalse(releasedAtRest.controls.canArm, "firmware rejects arm while STOP is latched")
        assertFalse(releasedAtRest.controls.canDisarm)
        assertTrue(releasedAtRest.controls.canReference)
        assertFalse(StatusBadge("Fault: stopped", Tone.Bad) in releasedAtRest.statusRow.badges)

        // STOP, then Disarm: released, reference lost, still latched.
        val disarmedAfterStop = model(armed = false, referenced = false)
        assertEquals("STOP latched.\nSet the reference to clear it.", disarmedAfterStop.jogPad.jogHint)
        assertFalse(disarmedAfterStop.controls.canDisarm)
        assertTrue(disarmedAfterStop.controls.canReference)

        assertEquals(
            "Timing fault: position lost.\nDisarm, turn the head to a known pose,\nthen set the reference.",
            model(armed = true, referenced = false, fault = "timing_fault").jogPad.jogHint,
        )
        assertEquals(
            "Timing fault: position lost.\nTurn the head to a known pose,\nthen set the reference.",
            model(armed = false, referenced = false, fault = "timing_fault").jogPad.jogHint,
        )
        // Firmware stop(reason) always latches, so a timing fault is only ever reported alongside the latch:
        // only the redundant "stopped" fault is folded into the latch badge.
        assertEquals(
            listOf(
                StatusBadge("Armed", Tone.Good),
                StatusBadge("No reference", Tone.Warn),
                StatusBadge("STOP latched", Tone.Bad),
                StatusBadge("Fault: timing fault", Tone.Bad),
            ),
            model(armed = true, referenced = false, fault = "timing_fault").statusRow.badges,
        )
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
        assertFalse(onlineWithoutDevice.jogPad.canJog)
        assertEquals("Connecting…", onlineWithoutDevice.jogPad.jogHint)
        assertTrue(onlineWithoutDevice.statusRow.isEmpty)
        assertNull(onlineWithoutDevice.readout.panDegrees)
        assertEquals("Position unknown until referenced.", onlineWithoutDevice.readout.footnote)
        assertFalse(onlineWithoutDevice.controls.canArm)
        assertFalse(onlineWithoutDevice.controls.canDisarm)
        assertFalse(onlineWithoutDevice.controls.canReference)
        assertFalse(onlineWithoutDevice.controls.canCenter)
        assertFalse(onlineWithoutDevice.presets.canRecallPreset)
        assertFalse(onlineWithoutDevice.presets.canEditPreset)
        assertEquals(PresetEditAvailability.Connecting, onlineWithoutDevice.presetEditAvailability)
    }
}
