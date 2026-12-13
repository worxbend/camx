package dev.camx.remote.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Single-flight coroutine slot with identity-checked cleanup safe under immediate dispatchers. */
internal class SingleFlightJob {
    private var job: Job? = null

    val isActive: Boolean get() = job?.isActive == true

    fun launchIfIdle(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit) {
        if (isActive) return
        start(scope, block)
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
