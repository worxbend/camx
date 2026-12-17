package dev.camx.remote.session

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.FirmwareCode
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.MAX_SEQ
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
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
    /**
     * The firmware rejects a changed vector while jogging; re-aim (brake, wait, send) past this speed change.
     * A reversed axis or a switch to the other axis always re-aims, whatever its size.
     */
    val reaimThreshold: Double = 0.5,
) {
    init {
        require(tickMs > 0L) { "tickMs must be positive" }
        require(pollMs > 0L) { "pollMs must be positive" }
        require(heartbeatMs > 0L) { "heartbeatMs must be positive" }
        require(jogRenewMs > 0L) { "jogRenewMs must be positive" }
        require(jogSettleMs >= 0L) { "jogSettleMs must be non-negative" }
        require(jogSettleMaxMs >= jogSettleMs) { "jogSettleMaxMs must be >= jogSettleMs" }
        require(idlePollMs > 0L) { "idlePollMs must be positive" }
        require(reaimThreshold.isFinite() && reaimThreshold > 0.0) {
            "reaimThreshold must be finite and positive"
        }
    }
}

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

    // Explicit capacity: Channel.BUFFERED with non-SUSPEND overflow shrinks to capacity 1 in kotlinx.coroutines.
    private val _notices = Channel<Notice>(
        capacity = NOTICE_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** One-shot user notices that do not replay across configuration changes. */
    val notices: Flow<Notice> = _notices.receiveAsFlow()

    private val mutex = Mutex()
    private val jogTracker = JogTracker()
    private var loop: Job? = null

    private var known: DeviceState? = null
    private var link = Link.Connecting
    private var owned = false
    private var closed = false
    private var needsRefresh = true
    private var lastSentSeq: Long? = null
    private var seqExhaustedEpoch: Long? = null
    private var lastReadAt = NEVER
    private var lastReadAttemptAt = NEVER
    private var lastMutationAt = NEVER
    private var stopGeneration = 0
    private var mutationRevision = 0
    private var armUnconfirmed = false
    private var stopPending = false
    /** A state adopted since the latest STOP (same generation) showed the latch: that STOP certainly landed. */
    private var latchSeenSinceStop = false
    private var lastOfflineMessage = MSG_OFFLINE
    private var pendingOp: String? = null
    private var notice: Notice? = null
    private var noticeCount = 0L

    /** Starts (or restarts) the session. Ownership always starts false: no auto-arm. */
    fun start() {
        if (loop?.isActive == true) return
        stopGeneration++
        mutationRevision++
        closed = false
        owned = false
        // Preserve stopPending and armUnconfirmed (plus lastSentSeq when armUnconfirmed) until
        // fresh GET /api/state confirms the camera is disarmed, stopped, or on a new epoch.
        lastOfflineMessage = MSG_OFFLINE
        needsRefresh = true
        if (!armUnconfirmed) lastSentSeq = null
        pendingOp = null
        seqExhaustedEpoch = null
        jogTracker.reset()
        link = Link.Connecting
        publish()
        loop = scope.launch { run() }
    }

    /** Stops polling and heartbeats. Does not send anything by itself. */
    fun close() {
        closed = true
        loop?.cancel()
        loop = null
    }

    /** True when this session owns an armed camera, has a jog active/desired, or has an unconfirmed arm or STOP. */
    fun needsEmergencyStop(): Boolean =
        (owned && known?.armed == true) ||
            jogTracker.isActiveOrDesired ||
            pendingOp == Command.Arm.op ||
            armUnconfirmed ||
            stopPending

    /** App left the foreground: STOP if anything could move, then go quiet. */
    fun onBackground() {
        if (needsEmergencyStop()) stop()
        close()
    }

    /** Desired jog from the pad. Zero is sent promptly; non-zero follows the lease rules. */
    fun setJog(vector: JogVector) {
        jogTracker.onDesiredChange(vector, now())
    }

    /** Latched STOP, sent immediately on its own request. Never retried automatically. */
    fun stop() {
        val token = beginStop()
        scope.launch { dispatchStop(token) }
    }

    /** Sends latched STOP immediately and suspends until the camera replies or fails. */
    suspend fun stopAndAwait() {
        val token = beginStop()
        dispatchStop(token)
    }

    /** A user command. Reads state first if needed; returns true when the camera accepted it. */
    suspend fun send(command: Command): Boolean {
        require(command !is Command.Stop) { "use stop()" }
        val genAtCall = stopGeneration
        return mutex.withLock {
            if (closed || genAtCall != stopGeneration || link == Link.Unauthorized) return@withLock false
            val wasOffline = link == Link.Offline
            if (known == null || needsRefresh) refresh()
            if (closed || genAtCall != stopGeneration || link == Link.Unauthorized) return@withLock false
            if (known == null || needsRefresh) {
                if (wasOffline) {
                    notify(lastOfflineMessage)
                    publish()
                }
                return@withLock false
            }
            pendingOp = command.op
            publish()
            try {
                mutate(command)
            } finally {
                pendingOp = null
                publish()
            }
        }
    }

    private fun beginStop(): StopToken {
        val wasHazardous = needsEmergencyStop()
        stopGeneration++
        armUnconfirmed = false
        stopPending = wasHazardous
        latchSeenSinceStop = false
        lastSentSeq = null
        // STOP rotates the epoch on the camera, so the cached epoch/seq are stale even before the reply:
        // the next command re-reads state instead of drawing a "stale" rejection blamed on another controller.
        needsRefresh = true
        jogTracker.clearOnStop()
        owned = false
        publish()
        return StopToken(stopGeneration, mutationRevision, wasHazardous)
    }

    private suspend fun dispatchStop(token: StopToken) {
        val reply = try {
            transport.command(Command.Stop.encode(null, null))
        } catch (e: CancellationException) {
            if (token.generation == stopGeneration) {
                needsRefresh = true
                publish()
            }
            throw e
        }
        if (token.generation != stopGeneration || token.revision != mutationRevision) {
            needsRefresh = true
            publish()
            return
        }
        when (reply) {
            is Reply.State -> adopt(reply.state, Command.Stop, token.generation, reply.accepted)
            Reply.Unauthorized -> unauthorized()
            Reply.Timeout, is Reply.Failed -> {
                // A state read after this STOP already showed the latch: the STOP landed and only its reply was
                // lost, so no "press STOP again" (even if a later read failed and the link went offline meanwhile).
                if (!latchSeenSinceStop) {
                    stopPending = token.wasHazardous
                    needsRefresh = true
                    notify(MSG_STOP_UNCONFIRMED)
                }
            }
        }
        publish()
    }

    private suspend fun run() {
        while (currentCoroutineContext().isActive && link != Link.Unauthorized) {
            mutex.withLock { step(now()) }
            delay(timing.tickMs)
        }
    }

    private suspend fun step(nowMs: Long) {
        val device = known
        if (device == null || needsRefresh) {
            val gap = if (link == Link.Offline) timing.pollMs else 0L
            if (nowMs - lastReadAttemptAt >= gap) refresh()
            return
        }
        val heartbeatDue = owned && device.armed && !device.stopped &&
            nowMs - lastMutationAt >= timing.heartbeatMs
        when (val action = jogTracker.nextAction(nowMs, device, owned, timing)) {
            is JogAction.Send -> mutate(Command.Jog(action.vector))
            JogAction.WaitIdle -> when {
                heartbeatDue -> mutate(Command.Heartbeat)
                nowMs - lastReadAt >= timing.idlePollMs -> refresh()
            }
            JogAction.None -> when {
                jogTracker.needsRenewal(nowMs, timing) -> mutate(Command.Jog(jogTracker.activeJog))
                heartbeatDue -> mutate(Command.Heartbeat)
                nowMs - lastReadAt >= timing.pollMs -> refresh()
            }
        }
    }

    private suspend fun refresh() {
        val generation = stopGeneration
        val reply = transport.readState()
        lastReadAttemptAt = now()
        if (generation != stopGeneration) {
            needsRefresh = true
            publish()
            return
        }
        when (reply) {
            is Reply.State -> adopt(reply.state, command = null, generation, reply.accepted)
            Reply.Unauthorized -> unauthorized()
            Reply.Timeout -> markOffline(MSG_OFFLINE)
            is Reply.Failed -> markOffline(msgRefreshFailed(reply.kind))
        }
        publish()
    }

    private fun markOffline(message: String) {
        lastOfflineMessage = message
        // An unconfirmed hazardous STOP outranks connectivity advice: keep telling the user to press STOP again.
        if (link != Link.Offline) notify(if (stopPending) MSG_STOP_UNCONFIRMED else message)
        link = Link.Offline
        needsRefresh = true
        jogTracker.dropJog()
    }

    private suspend fun mutate(command: Command): Boolean {
        val base = known ?: return false
        if (command.needsOwnership && !owned) {
            if (command is Command.Jog) jogTracker.dropJog() else notify(MSG_NOT_OWNED)
            publish()
            return false
        }
        val seq = nextSequence(base) ?: return false
        val generation = stopGeneration
        lastSentSeq = seq
        if (command == Command.Arm) armUnconfirmed = true
        val sentAt = now()
        val reply = sendCommandOrAbort(command.encode(base.epoch, seq))
        if (generation != stopGeneration) {
            needsRefresh = true
            publish()
            return false
        }
        val accepted = applyMutationReply(command, reply, generation, sentAt)
        publish()
        return accepted
    }

    private fun nextSequence(base: DeviceState): Long? {
        if (base.epoch in 0L..MAX_SEQ && base.seq in 0L until MAX_SEQ) {
            return base.seq + 1L
        }
        jogTracker.dropJog()
        owned = false
        if (seqExhaustedEpoch != base.epoch) {
            seqExhaustedEpoch = base.epoch
            notify(MSG_SEQ_EXHAUSTED)
        }
        publish()
        return null
    }

    private suspend fun sendCommandOrAbort(body: String): Reply = try {
        transport.command(body)
    } catch (e: CancellationException) {
        needsRefresh = true
        jogTracker.dropJog()
        publish()
        throw e
    }

    private fun applyMutationReply(
        command: Command,
        reply: Reply,
        generation: Int,
        sentAt: Long,
    ): Boolean = when (reply) {
        is Reply.State -> applyStateMutationReply(command, reply, generation, sentAt)
        Reply.Unauthorized -> {
            unauthorized()
            false
        }
        Reply.Timeout -> {
            // The action may already have started on the device: never resend it.
            needsRefresh = true
            jogTracker.dropJog()
            notify(msgTimeout(command.op))
            false
        }
        is Reply.Failed -> {
            // The action may already have reached the device: never resend it.
            needsRefresh = true
            jogTracker.dropJog()
            notify(msgCommandFailed(command.op))
            false
        }
    }

    private fun applyStateMutationReply(
        command: Command,
        reply: Reply.State,
        generation: Int,
        sentAt: Long,
    ): Boolean {
        val code = reply.state.resultCode
        if (code != FirmwareCode.Invalid && code != FirmwareCode.Stale) {
            lastMutationAt = sentAt
        }
        val lapsed = command is Command.Jog && jogTracker.isLapsedRenewal(command.vector, reply)
        adopt(reply.state, command, generation, reply.accepted)
        if (command is Command.Jog) {
            jogTracker.applyOutcome(
                command.vector,
                resolveJogOutcome(command.vector, reply.accepted, lapsed),
                sentAt,
            )
        }
        if (!reply.accepted && command !is Command.Heartbeat && !lapsed) {
            notify(friendlyResult(code))
        }
        return reply.accepted
    }

    private fun resolveJogOutcome(vector: JogVector, accepted: Boolean, lapsed: Boolean): JogOutcome = when {
        accepted && (owned || vector.isZero) -> JogOutcome.Accepted
        lapsed && owned -> JogOutcome.LapsedRenewal
        else -> JogOutcome.Rejected
    }

    private fun adopt(next: DeviceState, command: Command?, generation: Int, accepted: Boolean) {
        if (generation != stopGeneration) {
            needsRefresh = true // overtaken by a STOP; read fresh state instead
            return
        }
        if (command != null && command !is Command.Stop) {
            mutationRevision++
        }
        val previous = known
        owned = when {
            !next.armed || next.stopped -> false
            command == Command.Arm && accepted -> true
            !owned -> false
            previous != null && previous.epoch != next.epoch -> false
            next.resultCode == FirmwareCode.Stale -> false
            command == null && next.seq != previous?.seq && next.seq != lastSentSeq -> false // foreign controller
            else -> true
        }
        if (!next.armed || next.stopped || (previous != null && previous.epoch != next.epoch)) {
            stopPending = false
        }
        armUnconfirmed = shouldRetainUnconfirmedArm(previous, next, command)
        lastSentSeq = null
        if (next.epoch != seqExhaustedEpoch || next.seq < MAX_SEQ) {
            seqExhaustedEpoch = null
        }
        if (!owned) jogTracker.dropJog()
        if (next.stopped) latchSeenSinceStop = true
        known = next
        needsRefresh = false
        link = Link.Online
        lastReadAt = now()
    }

    private fun shouldRetainUnconfirmedArm(
        previous: DeviceState?,
        next: DeviceState,
        command: Command?,
    ): Boolean {
        if (!armUnconfirmed || !next.armed || next.stopped) return false
        if (previous == null || previous.epoch != next.epoch) return false
        if (next.resultCode == FirmwareCode.Stale) return false
        return when (command) {
            // Once already known armed, an unreached non-Arm command (e.g. timed-out Disarm or
            // Motion) leaves the camera at previous.seq while lastSentSeq holds the unreached
            // sequence. Keep initial Arm verification strict (exact lastSentSeq) when !previous.armed.
            null -> next.seq == lastSentSeq || (previous.armed && next.seq == previous.seq)
            Command.Arm, Command.Stop -> false
            else -> next.seq == lastSentSeq || next.seq == previous.seq
        }
    }

    private fun unauthorized() {
        link = Link.Unauthorized
        owned = false
        armUnconfirmed = false
        stopPending = false
        jogTracker.dropJog()
        notify(MSG_UNAUTHORIZED)
    }

    private fun notify(text: String) {
        val next = Notice(++noticeCount, text)
        notice = next
        _notices.trySend(next)
    }

    private fun publish() {
        _state.value = SessionState(link, known, owned, jogTracker.isActive, pendingOp, notice)
    }

    private data class StopToken(val generation: Int, val revision: Int, val wasHazardous: Boolean)

    private companion object {
        const val NEVER = Long.MIN_VALUE / 4
        const val NOTICE_BUFFER_CAPACITY = 64
    }
}
