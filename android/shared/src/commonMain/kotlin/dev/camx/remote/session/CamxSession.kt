package dev.camx.remote.session

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.MAX_SEQ
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Link { Connecting, Online, Offline, Unauthorized }

/** One user-visible message; [id] changes for every new message. */
data class Notice(val id: Long, val text: String)

data class SessionState(
    val link: Link = Link.Connecting,
    val device: DeviceState? = null,
    /** True only after this app armed the session and nobody else has touched it since. */
    val owned: Boolean = false,
    val jogActive: Boolean = false,
    val pendingOp: String? = null,
    val notice: Notice? = null,
)

data class SessionTiming(
    val tickMs: Long = 50,
    val pollMs: Long = 700,
    val heartbeatMs: Long = 1_000,
    /** Lease is 500 ms on the device; renew this long after the previous jog was sent, not answered. */
    val jogRenewMs: Long = 200,
    /** A new drag must hold a vector this long before it is sent, so a flick lands on its final value... */
    val jogSettleMs: Long = 120,
    /** ...but a finger that keeps sliding starts the jog after this long anyway. */
    val jogSettleMaxMs: Long = 400,
    /** While waiting for braking to end before a new jog, poll this often. */
    val idlePollMs: Long = 150,
    /** The firmware rejects a changed vector while jogging; re-aim (brake, wait, send) past this change. */
    val reaimThreshold: Double = 0.5,
)

/**
 * Enforces the API v1 session rules for one camera:
 * read state first, seq strictly increasing, adopt epoch/seq from every reply, heartbeat each
 * second while this app owns an armed session, renew an unchanged jog vector before its lease
 * ends, zero jog on release, never auto-arm, never retry a mutation (re-read state instead).
 *
 * Requests are serialized by [mutex]. STOP alone bypasses it so it goes out at once; replies of
 * requests started before a STOP are not adopted. All state is confined to [scope]'s dispatcher,
 * which must be single-threaded (Main on Android, the test scheduler in tests).
 */
class CamxSession(
    private val transport: CamxTransport,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val timing: SessionTiming = SessionTiming(),
) {
    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var loop: Job? = null

    private var known: DeviceState? = null
    private var link = Link.Connecting
    private var owned = false
    private var needsRefresh = true
    private var lastSentSeq: Long? = null
    private var lastReadAt = NEVER
    private var lastReadAttemptAt = NEVER
    private var lastMutationAt = NEVER
    private var lastJogAt = NEVER
    private var activeJog = JogVector.Zero
    private var desiredJog = JogVector.Zero
    private var desiredSince = NEVER
    private var engagedAt = NEVER
    private var jogBlocked = false
    private var stopGeneration = 0
    private var pendingOp: String? = null
    private var notice: Notice? = null
    private var noticeCount = 0L

    /** Starts (or restarts) the session. Ownership always starts false: no auto-arm. */
    fun start() {
        if (loop?.isActive == true) return
        owned = false
        needsRefresh = true
        activeJog = JogVector.Zero
        desiredJog = JogVector.Zero
        link = Link.Connecting
        publish()
        loop = scope.launch { run() }
    }

    /** Stops polling and heartbeats. Does not send anything by itself. */
    fun close() {
        loop?.cancel()
        loop = null
    }

    /** App left the foreground: STOP if anything could move, then go quiet. */
    fun onBackground() {
        val armedHere = owned && known?.armed == true
        if (armedHere || !activeJog.isZero || !desiredJog.isZero) stop()
        close()
    }

    /** Desired jog from the pad. Zero is sent promptly; non-zero follows the lease rules. */
    fun setJog(vector: JogVector) {
        if (vector == desiredJog) return
        if (vector.isZero) jogBlocked = false
        if (desiredJog.isZero && !vector.isZero) engagedAt = now()
        if (activeJog.isZero && !vector.isZero) desiredSince = now() // not moving yet: wait for the final value
        desiredJog = vector
    }

    /** Latched STOP, sent immediately on its own request. Never retried automatically. */
    fun stop() {
        stopGeneration++
        val generation = stopGeneration
        desiredJog = JogVector.Zero
        activeJog = JogVector.Zero
        jogBlocked = false
        owned = false
        publish()
        scope.launch {
            when (val reply = transport.command(Command.Stop.encode(null, null))) {
                is Reply.State -> adopt(reply.state, Command.Stop, generation, reply.accepted)
                Reply.Unauthorized -> unauthorized()
                else -> notify(MSG_STOP_UNCONFIRMED)
            }
            publish()
        }
    }

    /** A user command. Reads state first if needed; returns true when the camera accepted it. */
    suspend fun send(command: Command): Boolean {
        require(command !is Command.Stop) { "use stop()" }
        return mutex.withLock {
            if (known == null || needsRefresh) refresh()
            if (known == null || needsRefresh) {
                notify(MSG_OFFLINE)
                publish()
                false
            } else {
                pendingOp = command.op
                publish()
                mutate(command).also {
                    pendingOp = null
                    publish()
                }
            }
        }
    }

    private suspend fun run() {
        while (currentCoroutineContext().isActive && link != Link.Unauthorized) {
            mutex.withLock { step(now()) }
            delay(timing.tickMs)
        }
    }

    private suspend fun step(t: Long) {
        val device = known
        if (device == null || needsRefresh) {
            val gap = if (link == Link.Offline) timing.pollMs else 0
            if (t - lastReadAttemptAt >= gap) refresh()
            return
        }
        when (val action = jogAction(t, device)) {
            is JogAction.Send -> return run { mutate(Command.Jog(action.vector)) }
            JogAction.WaitIdle -> return run { if (t - lastReadAt >= timing.idlePollMs) refresh() }
            JogAction.None -> Unit
        }
        when {
            !activeJog.isZero && t - lastJogAt >= timing.jogRenewMs -> mutate(Command.Jog(activeJog))
            owned && device.armed && !device.stopped && t - lastMutationAt >= timing.heartbeatMs ->
                mutate(Command.Heartbeat)
            t - lastReadAt >= timing.pollMs -> refresh()
        }
    }

    private fun jogAction(t: Long, device: DeviceState): JogAction {
        val desired = desiredJog
        return when {
            desired.isZero -> if (activeJog.isZero) JogAction.None else JogAction.Send(JogVector.Zero)
            jogBlocked || !owned -> JogAction.None
            !activeJog.isZero ->
                if (desired.distanceTo(activeJog) < timing.reaimThreshold) JogAction.None
                else JogAction.Send(JogVector.Zero) // brake first; the new vector follows at rest
            t - desiredSince < timing.jogSettleMs && t - engagedAt < timing.jogSettleMaxMs -> JogAction.None
            device.moving || device.jogging -> JogAction.WaitIdle
            else -> JogAction.Send(desired)
        }
    }

    private suspend fun refresh() {
        lastReadAttemptAt = now()
        val generation = stopGeneration
        when (val reply = transport.readState()) {
            is Reply.State -> adopt(reply.state, command = null, generation, reply.accepted)
            Reply.Unauthorized -> unauthorized()
            Reply.Timeout, is Reply.Failed -> {
                if (link != Link.Offline) notify(MSG_OFFLINE)
                link = Link.Offline
                dropJog()
            }
        }
        publish()
    }

    private suspend fun mutate(command: Command): Boolean {
        val base = known ?: return false
        if (command.needsOwnership && !owned) {
            if (command is Command.Jog) activeJog = JogVector.Zero else notify(MSG_NOT_OWNED)
            return false
        }
        val seq = base.seq + 1
        if (seq > MAX_SEQ) {
            notify(MSG_SEQ_EXHAUSTED)
            return false
        }
        val generation = stopGeneration
        lastSentSeq = seq
        val sentAt = now()
        val reply = transport.command(command.encode(base.epoch, seq))
        var lapsed = false
        val accepted = when (reply) {
            is Reply.State -> {
                lastMutationAt = now()
                lapsed = command is Command.Jog && isLapsedRenewal(command.vector, reply)
                adopt(reply.state, command, generation, reply.accepted)
                if (!reply.accepted && command !is Command.Heartbeat && !lapsed) notify(friendlyResult(reply.state.result))
                reply.accepted
            }
            Reply.Unauthorized -> {
                unauthorized()
                false
            }
            Reply.Timeout, is Reply.Failed -> {
                // The action may already have started on the device: never resend it.
                needsRefresh = true
                dropJog()
                notify(msgTimeout(command.op))
                false
            }
        }
        if (command is Command.Jog) afterJog(command.vector, accepted, lapsed, sentAt)
        publish()
        return accepted
    }

    /**
     * A renewal of the running jog that came back "busy": it arrived after the 500 ms lease, so the
     * camera is braking and saw a new jog. That is the network's fault, not the user's.
     */
    private fun isLapsedRenewal(vector: JogVector, reply: Reply.State) =
        !reply.accepted && reply.state.result == "busy" && !vector.isZero && vector == activeJog

    private fun afterJog(vector: JogVector, accepted: Boolean, lapsed: Boolean, sentAt: Long) {
        if (accepted) {
            activeJog = vector
            lastJogAt = sentAt // the device's lease runs from when it received this jog
        } else if (lapsed) {
            activeJog = JogVector.Zero // the finger is still down: jogAction waits for rest, then resends
        } else {
            activeJog = JogVector.Zero
            if (!vector.isZero) jogBlocked = true // wait for the finger to lift before trying again
        }
    }

    private fun adopt(next: DeviceState, command: Command?, generation: Int, accepted: Boolean) {
        if (generation != stopGeneration) {
            needsRefresh = true // overtaken by a STOP; read fresh state instead
            return
        }
        val previous = known
        owned = when {
            !next.armed || next.stopped -> false
            command == Command.Arm && accepted -> true
            !owned -> false
            previous != null && previous.epoch != next.epoch -> false
            next.result == "stale" -> false
            command == null && next.seq != previous?.seq && next.seq != lastSentSeq -> false // foreign controller
            else -> true
        }
        if (!owned) dropJog()
        known = next
        needsRefresh = false
        link = Link.Online
        lastReadAt = now()
    }

    private fun dropJog() {
        activeJog = JogVector.Zero
        if (!desiredJog.isZero) jogBlocked = true
    }

    private fun unauthorized() {
        link = Link.Unauthorized
        owned = false
        dropJog()
        notify(MSG_UNAUTHORIZED)
    }

    private fun notify(text: String) {
        notice = Notice(++noticeCount, text)
    }

    private fun publish() {
        _state.value = SessionState(link, known, owned, !activeJog.isZero, pendingOp, notice)
    }

    private sealed interface JogAction {
        data object None : JogAction
        data object WaitIdle : JogAction
        data class Send(val vector: JogVector) : JogAction
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE / 4
    }
}
