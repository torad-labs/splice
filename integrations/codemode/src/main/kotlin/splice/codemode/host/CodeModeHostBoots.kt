// NEW: a failed host generation is observed without starting its replacement or rerunning source.
package splice.codemode.host

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import splice.codemode.SharedWorkerChannel
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class CodeModeHostBoots(
    private val scope: CoroutineScope,
    private val start: CodeModeHostStart,
    private val lock: ReentrantLock,
    private val log: LogSink = LogSink {},
) {
    /** Called under the placement lock; opening a cell is the only action that boots a host. */
    fun open(host: CodeModePoolHost): Deferred<SharedWorkerChannel> {
        host.boot?.let {
            if (reusable(it)) return it
            lost(host, it)
        }
        val boot = scope.async(start = CoroutineStart.LAZY) { start.open() }
        host.boot = boot
        scope.launch {
            var started = false
            try {
                Cancellables.runCatchingBestEffort {
                    val channel = boot.await()
                    channel.afterExit {
                        channel.death?.let { log("[code-mode] worker task died: $it; worker process retired") }
                        lost(host, boot)
                    }
                    started = true
                }.onFailure { failure ->
                    HandledFailures.record("codemode.hostBoots.open", failure, log)
                }
            } finally {
                if (!started) lost(host, boot)
            }
        }
        return boot
    }

    /** Completion is immutable: inspect a cached result without awaiting under the placement lock. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun reusable(boot: Deferred<SharedWorkerChannel>): Boolean = if (boot.isCompleted) {
        boot.getCompletionExceptionOrNull() == null && !boot.getCompleted().isClosed
    } else {
        !boot.isCancelled
    }

    private fun lost(host: CodeModePoolHost, boot: Deferred<SharedWorkerChannel>) {
        lock.withLock {
            if (host.boot !== boot) return
            host.boot = null
            host.draining = false
            host.sessions.filter { it.closing }.forEach {
                host.sessions.remove(it)
                it.retired.complete(Unit)
            }
            host.sessions.forEach {
                it.initialized = false
                it.opening = null
            }
        }
        log("[code-mode] host generation ended; placement cleared")
    }
}
