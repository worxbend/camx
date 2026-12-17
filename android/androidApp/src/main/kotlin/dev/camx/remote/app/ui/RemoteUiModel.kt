package dev.camx.remote.app.ui

import androidx.compose.runtime.Immutable
import dev.camx.remote.discovery.DEFAULT_HTTP_PORT
import dev.camx.remote.discovery.FoundDevice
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
internal const val SIGNAL_FADING_MS = 2_500L

@Immutable
data class DiscoverDeviceItem(
    val key: String,
    val name: String,
    val detail: String,
    val isManual: Boolean,
    val isFading: Boolean,
)

/** The camera's address as shown to the user: host, plus the port when it is not the HTTP default. */
internal val FoundDevice.endpointLabel: String
    get() = if (port != DEFAULT_HTTP_PORT) "$host:$port" else host

/**
 * Token prompt title: the address the token will be sent to. A saved token only goes to the address it was
 * entered for, so a prompt for a camera the user already set up means its address changed (or someone else
 * claims it). The beacon's name is attacker-controllable (it could read "cam (192.168.1.40)"), so it stays out.
 */
internal fun tokenPromptTitle(device: FoundDevice): String = "API token for ${device.endpointLabel}"

/** Token prompt body; names the camera as it introduced itself. */
internal fun tokenPromptText(device: FoundDevice): String =
    "Enter the API_TOKEN set in the firmware of \u201C${device.name}\u201D. " +
        "It is stored on this phone only and sent only to this address."

internal fun toDiscoverDeviceItem(
    device: FoundDevice,
    nowMs: Long,
    fadingThresholdMs: Long = SIGNAL_FADING_MS,
): DiscoverDeviceItem {
    val origin = if (device.isManual) "saved, added by IP" else device.firmware
    val endpoint = device.endpointLabel // never empty: FoundDevice requires a host
    val detail = if (origin.isEmpty()) endpoint else "$endpoint · $origin"
    val lastSeenMs = device.lastSeenMs
    return DiscoverDeviceItem(
        key = device.key,
        name = device.name,
        detail = detail,
        isManual = device.isManual,
        isFading = lastSeenMs != null && nowMs - lastSeenMs >= fadingThresholdMs,
    )
}

@Immutable
class DiscoverUiState(
    devices: List<DiscoverDeviceItem> = emptyList(),
    val discoveryError: String? = null,
    /** LAN access is denied (Android 17+): neither discovery nor connecting by IP can work until it is allowed. */
    val localNetworkBlocked: Boolean = false,
) {
    val devices: List<DiscoverDeviceItem> = devices.toList()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscoverUiState) return false
        return devices == other.devices &&
            discoveryError == other.discoveryError &&
            localNetworkBlocked == other.localNetworkBlocked
    }

    override fun hashCode(): Int {
        var result = devices.hashCode()
        result = 31 * result + (discoveryError?.hashCode() ?: 0)
        result = 31 * result + localNetworkBlocked.hashCode()
        return result
    }

    override fun toString(): String =
        "DiscoverUiState(devices=$devices, discoveryError=$discoveryError, localNetworkBlocked=$localNetworkBlocked)"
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
)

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
data class AxisLimits(
    val minimum: Double,
    val maximum: Double,
)

@Immutable
data class ReferenceDialogState(
    val panLimits: AxisLimits,
    val tiltLimits: AxisLimits,
    val lastPose: Pose,
)

internal enum class PresetEditAvailability {
    Connecting,
    UnsupportedFirmware,
    Offline,
    NeedsReferenceOrRest,
    Ready,
}

@Immutable
internal data class RemoteUiModel(
    val topBar: RemoteTopBarState,
    val showUnauthorizedBanner: Boolean,
    val statusRow: StatusRowState,
    val readout: ReadoutState,
    val jogPad: JogPadState,
    val controls: ControlsState,
    val presets: PresetsUiState,
    val presetEditAvailability: PresetEditAvailability,
)

@Immutable
internal data class RemoteRouteState(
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
                panLimits = AxisLimits(minimum = it.pan.minimum, maximum = it.pan.maximum),
                tiltLimits = AxisLimits(minimum = it.tilt.minimum, maximum = it.tilt.maximum),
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
    val presetEditAvailability = computePresetEditAvailability(session, state)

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
        presetEditAvailability = presetEditAvailability,
    )
}

private fun computePresetEditAvailability(
    session: SessionState,
    state: DeviceState?,
): PresetEditAvailability = when {
    session.link == Link.Connecting || (session.link == Link.Online && state == null) ->
        PresetEditAvailability.Connecting
    state != null && !state.supportsV11 ->
        PresetEditAvailability.UnsupportedFirmware
    session.link != Link.Online || state == null ->
        PresetEditAvailability.Offline
    !state.referenced || state.moving || state.jogging ->
        PresetEditAvailability.NeedsReferenceOrRest
    else ->
        PresetEditAvailability.Ready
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
        // Firmware reports every STOP as fault "stopped"; the "STOP latched" badge already says so.
        val faultRepeatsLatch = state.stopped && state.faultCode == FirmwareCode.Stopped
        if (!faultRepeatsLatch) faultBadgeText(state.faultCode)?.let { add(StatusBadge(it, Tone.Bad)) }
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
        state.stopped -> stoppedJogHint(state.faultCode, armed = state.armed)
        !state.referenced -> "Set the reference to begin"
        !state.armed -> "Arm the motors to move"
        !session.owned -> "Armed by another session.\nDisarm, then arm here."
        else -> ""
    }
}

/** Disarm keeps the latch (only reference clears it), so a released head is told the one remaining step. */
private fun stoppedJogHint(faultCode: FirmwareCode, armed: Boolean): String = when (faultCode) {
    FirmwareCode.TimingFault -> if (armed) {
        "Timing fault: position lost.\nDisarm, turn the head to a known pose,\nthen set the reference."
    } else {
        "Timing fault: position lost.\nTurn the head to a known pose,\nthen set the reference."
    }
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
    -> if (armed) {
        "STOP latched.\nDisarm, then set the reference."
    } else {
        "STOP latched.\nSet the reference to clear it."
    }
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
