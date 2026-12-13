package dev.camx.remote.app.ui

import androidx.compose.runtime.Immutable
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.Pose
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.session.Link
import dev.camx.remote.session.SessionState

// Mechanical envelope of the CAMX Mini; live limits come from the device state.
private const val DEFAULT_PAN_LIMIT = 170.0
private const val DEFAULT_TILT_MIN = -30.0
private const val DEFAULT_TILT_MAX = 50.0
private const val ETA_DISPLAY_THRESHOLD_S = 0.05

@Immutable
class DiscoverUiState(
    devices: List<FoundDevice> = emptyList(),
    val discoveryError: String? = null,
) {
    val devices: List<FoundDevice> = devices.toList()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscoverUiState) return false
        return devices == other.devices && discoveryError == other.discoveryError
    }

    override fun hashCode(): Int {
        var result = devices.hashCode()
        result = 31 * result + (discoveryError?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "DiscoverUiState(devices=$devices, discoveryError=$discoveryError)"
}

@Immutable
data class RemoteTopBarState(
    val title: String,
    val subtitle: String,
    val showProgress: Boolean,
)

@Immutable
data class StatusBadge(
    val text: String,
    val tone: Tone,
)

@Immutable
class StatusRowState(badges: List<StatusBadge>) {
    val badges: List<StatusBadge> = badges.toList()

    val isEmpty: Boolean get() = badges.isEmpty()

    override fun equals(other: Any?): Boolean =
        this === other || (other is StatusRowState && badges == other.badges)

    override fun hashCode(): Int = badges.hashCode()

    override fun toString(): String = "StatusRowState(badges=$badges)"
}

@Immutable
data class ReadoutState(
    val panDegrees: Double?,
    val panMin: Double,
    val panMax: Double,
    val panReadout: String,
    val tiltDegrees: Double?,
    val tiltMin: Double,
    val tiltMax: Double,
    val tiltReadout: String,
    val footnote: String,
)

@Immutable
data class JogPadState(
    val canJog: Boolean,
    val jogHint: String,
)

@Immutable
data class SpeedControlState(
    val canAdjustSpeed: Boolean,
    val speedScale: Double,
    val speedPercentLabel: String,
    val panMaxSpeed: Double,
    val tiltMaxSpeed: Double,
    val fullPadSpeedSummary: String?,
)

@Immutable
data class ControlsState(
    val armed: Boolean,
    val canArm: Boolean,
    val canDisarm: Boolean,
    val canReference: Boolean,
    val canCenter: Boolean,
    val supportsV11: Boolean,
    val speed: SpeedControlState,
) {
    val canAdjustSpeed: Boolean get() = speed.canAdjustSpeed
    val speedScale: Double get() = speed.speedScale
    val speedPercentLabel: String get() = speed.speedPercentLabel
    val panMaxSpeed: Double get() = speed.panMaxSpeed
    val tiltMaxSpeed: Double get() = speed.tiltMaxSpeed
    val fullPadSpeedSummary: String? get() = speed.fullPadSpeedSummary
}

@Immutable
class PresetsUiState(
    items: List<Preset>,
    val canRecallPreset: Boolean = false,
    val canEditPreset: Boolean = false,
    val supportsV11: Boolean = false,
    val subtitle: String = presetSubtitle(supportsV11),
) {
    val items: List<Preset> = items.toList()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PresetsUiState) return false
        return items == other.items &&
            canRecallPreset == other.canRecallPreset &&
            canEditPreset == other.canEditPreset &&
            supportsV11 == other.supportsV11 &&
            subtitle == other.subtitle
    }

    override fun hashCode(): Int {
        var result = items.hashCode()
        result = 31 * result + canRecallPreset.hashCode()
        result = 31 * result + canEditPreset.hashCode()
        result = 31 * result + supportsV11.hashCode()
        result = 31 * result + subtitle.hashCode()
        return result
    }

    override fun toString(): String =
        "PresetsUiState(items=$items, canRecallPreset=$canRecallPreset, canEditPreset=$canEditPreset, supportsV11=$supportsV11, subtitle=$subtitle)"
}

@Immutable
data class ReferenceDialogState(
    val panAxis: Axis,
    val tiltAxis: Axis,
    val lastPose: Pose,
)

@Immutable
data class RemoteUiModel(
    val topBar: RemoteTopBarState,
    val showUnauthorizedBanner: Boolean,
    val statusRow: StatusRowState,
    val readout: ReadoutState,
    val jogPad: JogPadState,
    val controls: ControlsState,
    val presets: PresetsUiState,
    val canSavePreset: Boolean,
) {
    val canJog: Boolean get() = jogPad.canJog
    val jogHint: String get() = jogPad.jogHint
    val canArm: Boolean get() = controls.canArm
    val canDisarm: Boolean get() = controls.canDisarm
    val canReference: Boolean get() = controls.canReference
    val canCenter: Boolean get() = controls.canCenter
    val supportsV11: Boolean get() = controls.supportsV11
}

@Immutable
data class RemoteRouteState(
    val device: FoundDevice,
    val uiModel: RemoteUiModel,
    val referenceDialog: ReferenceDialogState?,
)

internal fun toRemoteRouteState(device: FoundDevice, session: SessionState): RemoteRouteState {
    val deviceState = session.device
    return RemoteRouteState(
        device = device,
        uiModel = toRemoteUiModel(device, session),
        referenceDialog = deviceState?.let {
            ReferenceDialogState(
                panAxis = it.pan,
                tiltAxis = it.tilt,
                lastPose = it.lastPose,
            )
        },
    )
}

internal fun toRemoteUiModel(device: FoundDevice, session: SessionState): RemoteUiModel {
    val state = session.device
    val onlineState = state?.takeIf { session.link == Link.Online }
    val controls = buildControlsState(state = state, onlineState = onlineState, owned = session.owned)
    val canJog = onlineState != null && session.owned && onlineState.armed && !onlineState.stopped
    val jogHint = computeJogHint(session, state)
    val canSavePreset = onlineState != null &&
        controls.supportsV11 &&
        onlineState.referenced &&
        !onlineState.moving &&
        !onlineState.jogging

    return RemoteUiModel(
        topBar = buildTopBarState(device, session),
        showUnauthorizedBanner = session.link == Link.Unauthorized,
        statusRow = buildStatusRowState(state),
        readout = buildReadoutState(state),
        jogPad = JogPadState(canJog = canJog, jogHint = jogHint),
        controls = controls,
        presets = PresetsUiState(
            items = state?.presets.orEmpty(),
            canRecallPreset = controls.canCenter,
            canEditPreset = onlineState != null && controls.supportsV11,
            supportsV11 = controls.supportsV11,
        ),
        canSavePreset = canSavePreset,
    )
}

private fun buildTopBarState(device: FoundDevice, session: SessionState): RemoteTopBarState =
    RemoteTopBarState(
        title = device.name,
        subtitle = "${device.host} · ${linkLabel(session.link)}",
        showProgress = session.pendingOp != null || session.link == Link.Connecting,
    )

private fun buildStatusRowState(state: DeviceState?): StatusRowState {
    if (state == null) return StatusRowState(emptyList())
    val badges = buildList {
        add(StatusBadge(if (state.armed) "Armed" else "Released", if (state.armed) Tone.Good else Tone.Neutral))
        add(StatusBadge(if (state.referenced) "Referenced" else "No reference", if (state.referenced) Tone.Good else Tone.Warn))
        add(motionBadge(state))
        faultBadgeText(state.faultCode)?.let { add(StatusBadge(it, Tone.Bad)) }
        if (!state.storageOk) add(StatusBadge("Storage error", Tone.Bad))
        if (state.settingsDirty) add(StatusBadge("Unsaved until release", Tone.Warn))
    }
    return StatusRowState(badges)
}

private fun motionBadge(state: DeviceState): StatusBadge = when {
    state.stopped -> StatusBadge("STOP latched", Tone.Bad)
    state.moving -> StatusBadge(
        text = if (state.eta > ETA_DISPLAY_THRESHOLD_S) "Moving · ${formatEtaSeconds(state.eta)} s" else "Moving",
        tone = Tone.Good,
    )
    else -> StatusBadge("At rest", Tone.Neutral)
}

private fun buildReadoutState(state: DeviceState?): ReadoutState {
    val referenced = state?.referenced == true
    val panDegrees = state?.pan?.degrees?.takeIf { referenced }
    val tiltDegrees = state?.tilt?.degrees?.takeIf { referenced }
    return ReadoutState(
        panDegrees = panDegrees,
        panMin = state?.pan?.minimum ?: -DEFAULT_PAN_LIMIT,
        panMax = state?.pan?.maximum ?: DEFAULT_PAN_LIMIT,
        panReadout = panDegrees?.let { formatDegrees(it) } ?: UNKNOWN_READOUT,
        tiltDegrees = tiltDegrees,
        tiltMin = state?.tilt?.minimum ?: DEFAULT_TILT_MIN,
        tiltMax = state?.tilt?.maximum ?: DEFAULT_TILT_MAX,
        tiltReadout = tiltDegrees?.let { formatDegrees(it) } ?: UNKNOWN_READOUT,
        footnote = if (referenced) {
            "Open-loop estimate from the last reference."
        } else {
            "Position unknown until referenced."
        },
    )
}

private fun buildControlsState(
    state: DeviceState?,
    onlineState: DeviceState?,
    owned: Boolean,
): ControlsState {
    val armed = state?.armed == true
    val supportsV11 = state?.supportsV11 == true
    val speedScale = state?.motion?.speed?.coerceIn(SPEED_SCALE_MIN, SPEED_SCALE_MAX) ?: SPEED_SCALE_MAX
    val panMaxSpeed = state?.pan?.speed ?: 0.0
    val tiltMaxSpeed = state?.tilt?.speed ?: 0.0
    val speed = SpeedControlState(
        canAdjustSpeed = onlineState != null && supportsV11,
        speedScale = speedScale,
        speedPercentLabel = formatSpeedPercent(speedScale),
        panMaxSpeed = panMaxSpeed,
        tiltMaxSpeed = tiltMaxSpeed,
        fullPadSpeedSummary = formatFullPadSpeedSummary(panMaxSpeed, tiltMaxSpeed, speedScale),
    )
    return ControlsState(
        armed = armed,
        canArm = onlineState != null && !onlineState.armed && onlineState.referenced && !onlineState.stopped,
        canDisarm = onlineState != null && onlineState.armed,
        canReference = onlineState != null && !onlineState.armed,
        canCenter = onlineState != null && owned && onlineState.armed && !onlineState.moving && !onlineState.stopped,
        supportsV11 = supportsV11,
        speed = speed,
    )
}

private fun linkLabel(link: Link): String = when (link) {
    Link.Connecting -> "Connecting"
    Link.Online -> "Online"
    Link.Offline -> "Offline"
    Link.Unauthorized -> "Token refused"
}

private fun computeJogHint(session: SessionState, state: DeviceState?): String = when (session.link) {
    Link.Unauthorized -> "Enter the API token to connect"
    Link.Offline -> "Camera offline"
    Link.Connecting -> "Connecting…"
    Link.Online -> when {
        state == null -> "Connecting…"
        state.stopped -> stoppedJogHint(state.faultCode)
        !state.referenced -> "Set the reference to begin"
        !state.armed -> "Arm the motors to move"
        !session.owned -> "Armed by another session.\nDisarm, then arm here."
        else -> ""
    }
}

private fun stoppedJogHint(faultCode: FirmwareCode): String = when (faultCode) {
    FirmwareCode.TimingFault ->
        "Timing fault: position lost.\nDisarm, turn the head to a known pose,\nthen set the reference."
    FirmwareCode.Ok,
    FirmwareCode.Busy,
    FirmwareCode.NotArmed,
    FirmwareCode.NotReferenced,
    FirmwareCode.Stopped,
    FirmwareCode.Stale,
    FirmwareCode.Range,
    FirmwareCode.Invalid,
    FirmwareCode.Storage,
    is FirmwareCode.Unknown,
    -> "STOP latched.\nDisarm, then set the reference."
}

private fun faultBadgeText(faultCode: FirmwareCode): String? = when (faultCode) {
    FirmwareCode.Ok -> null
    FirmwareCode.Busy -> "Fault: busy"
    FirmwareCode.NotArmed -> "Fault: not armed"
    FirmwareCode.NotReferenced -> "Fault: not referenced"
    FirmwareCode.Stopped -> "Fault: stopped"
    FirmwareCode.Stale -> "Fault: stale"
    FirmwareCode.Range -> "Fault: range"
    FirmwareCode.Invalid -> "Fault: invalid"
    FirmwareCode.Storage -> "Fault: storage"
    FirmwareCode.TimingFault -> "Fault: timing fault"
    is FirmwareCode.Unknown -> "Fault: ${faultCode.raw.replace('_', ' ')}"
}

private fun presetSubtitle(supportsV11: Boolean): String = if (supportsV11) {
    "Tap to recall · hold to save or clear"
} else {
    "Tap to recall"
}
