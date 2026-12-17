package dev.camx.remote.session

import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.JogVector

internal sealed interface JogAction {
    data object None : JogAction
    data object WaitIdle : JogAction
    data class Send(val vector: JogVector) : JogAction
}

internal sealed interface JogOutcome {
    data object Accepted : JogOutcome
    data object LapsedRenewal : JogOutcome
    data object Rejected : JogOutcome
}

/**
 * Tracks desired vs. active jog state and enforces firmware lease, settling, braking,
 * and re-aim rules. Confined to [CamxSession]'s single-threaded dispatcher.
 */
internal class JogTracker {
    var activeJog: JogVector = JogVector.Zero
        private set
    private var desiredJog: JogVector = JogVector.Zero
    private var desiredSince: Long = NEVER
    private var engagedAt: Long = NEVER
    private var jogBlocked: Boolean = false
    private var lastJogAt: Long = NEVER

    val isActive: Boolean get() = !activeJog.isZero
    val isActiveOrDesired: Boolean get() = !activeJog.isZero || !desiredJog.isZero

    fun onDesiredChange(vector: JogVector, nowMs: Long) {
        if (vector == desiredJog) return
        if (vector.isZero) jogBlocked = false
        if (desiredJog.isZero && !vector.isZero) engagedAt = nowMs
        if (activeJog.isZero && !vector.isZero) desiredSince = nowMs // not moving yet: wait for the final value
        desiredJog = vector
    }

    fun nextAction(nowMs: Long, device: DeviceState, owned: Boolean, timing: SessionTiming): JogAction {
        val desired = desiredJog
        return when {
            desired.isZero -> if (activeJog.isZero) JogAction.None else JogAction.Send(JogVector.Zero)
            jogBlocked || !owned -> JogAction.None
            !activeJog.isZero ->
                if (needsReaim(desired, timing.reaimThreshold)) {
                    JogAction.Send(JogVector.Zero) // brake first; the new vector follows at rest
                } else {
                    JogAction.None
                }
            nowMs - desiredSince < timing.jogSettleMs && nowMs - engagedAt < timing.jogSettleMaxMs -> JogAction.None
            device.moving || device.jogging -> JogAction.WaitIdle
            else -> JogAction.Send(desired)
        }
    }

    /**
     * Small same-direction drift keeps the running jog (braking for it would stutter), but a new
     * direction always re-aims, however slow: an axis reversing sign, or the drag leaving every running
     * axis, must never keep renewing the old vector. The 50 ms tick can miss the zero a quick flick
     * across the dead zone passes through, so this cannot rely on seeing a release in between.
     */
    private fun needsReaim(desired: JogVector, threshold: Double): Boolean {
        val active = activeJog
        val reversed = desired.pan * active.pan < 0.0 || desired.tilt * active.tilt < 0.0
        val sharesAxis = (desired.pan != 0.0 && active.pan != 0.0) || (desired.tilt != 0.0 && active.tilt != 0.0)
        return reversed || !sharesAxis || desired.distanceTo(active) >= threshold
    }

    fun needsRenewal(nowMs: Long, timing: SessionTiming): Boolean =
        !activeJog.isZero && nowMs - lastJogAt >= timing.jogRenewMs

    /**
     * A renewal of the running jog that came back "busy": it arrived after the 500 ms lease, so the
     * camera is braking and saw a new jog. That is the network's fault, not the user's.
     */
    fun isLapsedRenewal(vector: JogVector, reply: Reply.State): Boolean =
        !reply.accepted &&
            reply.state.resultCode == FirmwareCode.Busy &&
            !vector.isZero &&
            vector == activeJog

    fun applyOutcome(vector: JogVector, outcome: JogOutcome, sentAt: Long) {
        when (outcome) {
            JogOutcome.Accepted -> {
                activeJog = vector
                lastJogAt = sentAt // the device's lease runs from when it received this jog
            }
            JogOutcome.LapsedRenewal -> {
                activeJog = JogVector.Zero // finger is still down: nextAction waits for rest, then resends
            }
            JogOutcome.Rejected -> {
                activeJog = JogVector.Zero
                if (!vector.isZero && !desiredJog.isZero) jogBlocked = true // wait for finger to lift before trying again
            }
        }
    }

    fun dropJog() {
        activeJog = JogVector.Zero
        if (!desiredJog.isZero) jogBlocked = true
    }

    fun clearOnStop() {
        reset()
    }

    fun reset() {
        activeJog = JogVector.Zero
        desiredJog = JogVector.Zero
        desiredSince = NEVER
        engagedAt = NEVER
        jogBlocked = false
        lastJogAt = NEVER
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE / 4
    }
}
