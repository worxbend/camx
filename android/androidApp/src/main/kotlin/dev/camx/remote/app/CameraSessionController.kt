package dev.camx.remote.app

import android.annotation.SuppressLint
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** Single-flight coroutine slot with identity-checked cleanup safe under immediate dispatchers. */
internal class SingleFlightJob {
    private var job: Job? = null

    val isActive: Boolean get() = job?.isActive == true

    fun launchIfIdle(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit): Boolean {
        if (isActive) return false
        start(scope, block)
        return true
    }

    fun replace(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit) {
        cancel()
        start(scope, block)
    }

    fun cancel() {
        val previous = job
        job = null
        previous?.cancel()
    }

    private fun start(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit) {
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            val current = coroutineContext[Job]
            try {
                block()
            } finally {
                if (job === current) {
                    job = null
                }
            }
        }
        job = launched
        launched.start()
        if (!launched.isActive && job === launched) {
            job = null
        }
    }
}

internal data class SessionCallbacks(
    val onStateChanged: (SessionState) -> Unit,
    val onNotice: (String) -> Unit,
    val onBackground: () -> Unit,
    val onClose: () -> Unit = {},
)

/**
 * Owns the active [CamxSession], foreground/background lifecycle, command/nudge scopes, and
 * thread-confined emergency STOP teardown that outlives ViewModel scope cancellation.
 */
internal class CameraSessionController(
    private val parentScope: CoroutineScope,
    private val transportFactory: (FoundDevice, String) -> CamxTransport,
    private val clock: () -> Long,
    // Process-scoped ProcessLifecycleOwner lifecycle, never an Activity lifecycle.
    @SuppressLint("StaticFieldLeak")
    private val processLifecycle: Lifecycle,
    private val callbacks: SessionCallbacks,
    private val sessionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val sessionScope =
        CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + sessionDispatcher)

    // Independent of viewModelScope so emergency STOPs finish before onClose() tears down HTTP.
    private val teardownScope = CoroutineScope(SupervisorJob() + sessionDispatcher)
    private val nudgeJob = SingleFlightJob()
    private val activeStopJobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    private var activeSession: CamxSession? = null
    private var activeSessionStopJob: Job? = null
    private var sessionCommandScope: CoroutineScope? = null
    private var sessionObserverScope: CoroutineScope? = null
    private var cleared = false

    // Process-level, so a rotation does not count as leaving the app.
    private val foregroundObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            onForeground()
        }

        override fun onStop(owner: LifecycleOwner) {
            onBackground()
        }
    }

    init {
        processLifecycle.addObserver(foregroundObserver)
    }

    fun open(device: FoundDevice, token: String, onOpened: (SessionState) -> Unit) {
        if (cleared) return
        detachActiveSession()

        val session = CamxSession(transportFactory(device, token), sessionScope, clock)
        activeSession = session
        activeSessionStopJob = null
        onOpened(session.state.value)
        observeSession(session)

        if (processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            ensureCommandScope()
            session.start()
        }
    }

    fun disconnect() {
        if (cleared) return
        detachActiveSession()
    }

    fun send(command: Command) {
        if (cleared) return
        val session = activeSession ?: return
        val scope = activeCommandScope() ?: return
        scope.launch {
            session.send(command)
        }
    }

    fun stop() {
        if (cleared) return
        nudgeJob.cancel()
        activeSession?.stop()
    }

    fun jog(vector: JogVector) {
        if (cleared) return
        nudgeJob.cancel()
        activeSession?.setJog(vector)
    }

    /** Short jog for accessibility actions, where dragging is not practical. */
    fun nudge(vector: JogVector) {
        if (cleared) return
        val session = activeSession ?: return
        val scope = activeCommandScope() ?: return
        nudgeJob.replace(scope) {
            session.setJog(vector)
            delay(NUDGE_MS)
            session.setJog(JogVector.Zero)
        }
    }

    fun clear() {
        if (cleared) return
        cleared = true
        processLifecycle.removeObserver(foregroundObserver)
        detachActiveSession()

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
                callbacks.onClose()
            } finally {
                teardownScope.cancel()
            }
        }
    }

    private fun launchBoundedTeardown(pendingStops: List<Job>) {
        teardownScope.launch {
            try {
                withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    pendingStops.forEach { it.join() }
                }
            } finally {
                try {
                    withContext(NonCancellable + cleanupDispatcher) {
                        callbacks.onClose()
                    }
                } finally {
                    teardownScope.cancel()
                }
            }
        }
    }

    private fun onForeground() {
        if (cleared) return
        val session = activeSession ?: return
        activeSessionStopJob = null
        ensureCommandScope()
        session.start()
    }

    private fun onBackground() {
        if (cleared) return
        callbacks.onBackground()
        val session = activeSession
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

    private fun detachActiveSession() {
        val session = activeSession
        val alreadyStopping = activeSessionStopJob?.isActive == true
        if (session != null && !alreadyStopping && session.needsEmergencyStop()) {
            launchEmergencyStop(session)
        }
        nudgeJob.cancel()
        cancelCommandScope()
        cancelSessionObservers()
        activeSession = null
        activeSessionStopJob = null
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

    private fun observeSession(session: CamxSession) {
        cancelSessionObservers()
        val observerScope =
            CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + sessionDispatcher)
        sessionObserverScope = observerScope
        observerScope.launch {
            session.state.collect { state ->
                if (activeSession === session) {
                    callbacks.onStateChanged(state)
                }
            }
        }
        observerScope.launch {
            session.notices.collect { notice ->
                if (activeSession === session) {
                    callbacks.onNotice(notice.text)
                }
            }
        }
    }

    private fun ensureCommandScope(): CoroutineScope {
        val existing = sessionCommandScope
        if (existing != null && existing.isActive) return existing
        val created =
            CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + sessionDispatcher)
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
    }
}
