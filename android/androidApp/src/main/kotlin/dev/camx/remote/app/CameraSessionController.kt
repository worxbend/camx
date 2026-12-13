package dev.camx.remote.app

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.session.CamxSession
import dev.camx.remote.session.SessionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

internal data class ActiveSession(
    val device: FoundDevice,
    val state: SessionState,
)

/**
 * Sole SSOT for the active [CamxSession], its command/nudge scopes, and thread-confined
 * emergency STOP teardown that outlives ViewModel scope cancellation.
 */
internal class CameraSessionController(
    private val parentScope: CoroutineScope,
    private val transportFactory: (FoundDevice, String) -> CamxTransport,
    private val clock: () -> Long,
    private val isForeground: () -> Boolean,
    private val onClose: () -> Unit = {},
    private val sessionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _activeSession = MutableStateFlow<ActiveSession?>(null)
    val activeSession: StateFlow<ActiveSession?> = _activeSession.asStateFlow()

    // Explicit capacity: Channel.BUFFERED with non-SUSPEND overflow shrinks to capacity 1 in kotlinx.coroutines.
    private val _notices = Channel<String>(
        capacity = NOTICE_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val notices: Flow<String> = _notices.receiveAsFlow()

    private val sessionScope = newSessionChildScope()

    // Independent of viewModelScope so emergency STOPs finish before onClose() tears down HTTP.
    private val teardownScope = CoroutineScope(SupervisorJob() + sessionDispatcher)
    private val nudgeJob = SingleFlightJob()
    private val activeStopJobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    private var currentSession: CamxSession? = null
    private var activeSessionStopJob: Job? = null
    private var sessionCommandScope: CoroutineScope? = null
    private var sessionObserverScope: CoroutineScope? = null
    private var cleared = false

    fun open(device: FoundDevice, token: String) {
        if (cleared) return
        detachActiveSession()

        val session = CamxSession(transportFactory(device, token), sessionScope, clock)
        currentSession = session
        activeSessionStopJob = null
        _activeSession.value = ActiveSession(device, session.state.value)
        observeSession(device, session)

        if (isForeground()) {
            ensureCommandScope()
            session.start()
        }
    }

    fun disconnect() {
        if (cleared) return
        detachActiveSession()
    }

    fun send(command: Command) {
        if (command is Command.Stop) {
            stop()
            return
        }
        if (cleared) return
        val session = currentSession ?: return
        val scope = activeCommandScope() ?: return
        scope.launch {
            session.send(command)
        }
    }

    fun stop() {
        if (cleared) return
        nudgeJob.cancel()
        val session = currentSession ?: return
        val stopJob = launchEmergencyStop(session)
        if (stopJob.isActive) {
            activeSessionStopJob = stopJob
        }
    }

    fun jog(vector: JogVector) {
        if (cleared) return
        nudgeJob.cancel()
        currentSession?.setJog(vector)
    }

    /** Short jog for accessibility actions, where dragging is not practical. */
    fun nudge(vector: JogVector) {
        if (cleared) return
        val session = currentSession ?: return
        val scope = activeCommandScope() ?: return
        nudgeJob.replace(scope) {
            session.setJog(vector)
            delay(NUDGE_MS)
            session.setJog(JogVector.Zero)
        }
    }

    fun onForeground() {
        if (cleared) return
        val session = currentSession ?: return
        activeSessionStopJob = null
        ensureCommandScope()
        session.start()
    }

    fun onBackground() {
        if (cleared) return
        val session = currentSession
        // Initiate emergency STOP before cancelling commands or closing the session so
        // Main.immediate cancellation of in-flight Arm cannot clear state beforehand.
        if (session != null && activeSessionStopJob?.isActive != true && session.needsEmergencyStop()) {
            val stopJob = launchEmergencyStop(session)
            if (stopJob.isActive) {
                activeSessionStopJob = stopJob
            }
        }
        nudgeJob.cancel()
        cancelCommandScope()
        session?.close()
    }

    fun clear() {
        if (cleared) return
        cleared = true
        detachActiveSession()
        _notices.close()

        val pendingStops = activeStopJobs.filter(Job::isActive)
        if (pendingStops.isEmpty()) {
            launchCleanupClose()
        } else {
            launchBoundedTeardown(pendingStops)
        }
    }

    private fun launchCleanupClose() {
        teardownScope.launch(cleanupDispatcher) {
            try {
                onClose()
            } finally {
                teardownScope.cancel()
            }
        }
    }

    private fun launchBoundedTeardown(pendingStops: List<Job>) {
        teardownScope.launch {
            try {
                val completed = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    pendingStops.forEach { it.join() }
                }
                if (completed == null) {
                    pendingStops.forEach(Job::cancel)
                }
            } finally {
                try {
                    withContext(NonCancellable + cleanupDispatcher) {
                        onClose()
                    }
                } finally {
                    teardownScope.cancel()
                }
            }
        }
    }

    private fun detachActiveSession() {
        val session = currentSession
        val alreadyStopping = activeSessionStopJob?.isActive == true
        cancelSessionObservers()
        if (session != null && !alreadyStopping && session.needsEmergencyStop()) {
            launchEmergencyStop(session)
        }
        nudgeJob.cancel()
        cancelCommandScope()
        currentSession = null
        activeSessionStopJob = null
        _activeSession.value = null
        session?.close()
    }

    private fun launchEmergencyStop(session: CamxSession): Job {
        val job = teardownScope.launch(start = CoroutineStart.LAZY) {
            val current = coroutineContext[Job]
            try {
                session.stopAndAwait()
            } finally {
                if (current != null) {
                    activeStopJobs.remove(current)
                    if (activeSessionStopJob === current) {
                        activeSessionStopJob = null
                    }
                }
            }
        }
        activeStopJobs.add(job)
        job.start()
        if (!job.isActive) {
            activeStopJobs.remove(job)
        }
        return job
    }

    private fun observeSession(device: FoundDevice, session: CamxSession) {
        cancelSessionObservers()
        val observerScope = newSessionChildScope()
        sessionObserverScope = observerScope
        observerScope.launch {
            session.state.collect { state ->
                if (currentSession === session) {
                    _activeSession.value = ActiveSession(device, state)
                }
            }
        }
        observerScope.launch {
            session.notices.collect { notice ->
                if (currentSession === session) {
                    _notices.trySend(notice.text)
                }
            }
        }
    }

    private fun newSessionChildScope(): CoroutineScope =
        CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + sessionDispatcher)

    private fun ensureCommandScope(): CoroutineScope {
        val existing = sessionCommandScope
        if (existing != null && existing.isActive) return existing
        val created = newSessionChildScope()
        sessionCommandScope = created
        return created
    }

    private fun activeCommandScope(): CoroutineScope? =
        sessionCommandScope?.takeIf(CoroutineScope::isActive)

    private fun cancelCommandScope() {
        sessionCommandScope?.cancel()
        sessionCommandScope = null
    }

    private fun cancelSessionObservers() {
        sessionObserverScope?.cancel()
        sessionObserverScope = null
    }

    private companion object {
        const val NUDGE_MS = 700L
        const val NOTICE_BUFFER_CAPACITY = 64
    }
}
