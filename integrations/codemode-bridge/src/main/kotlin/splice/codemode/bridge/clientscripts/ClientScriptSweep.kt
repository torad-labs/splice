package splice.codemode.bridge.clientscripts

import splice.codemode.bridge.state.retention.CodeModeSweeps
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.lang.ref.WeakReference
import java.util.concurrent.ScheduledFuture
import kotlin.time.Duration.Companion.minutes

/** Lets go of scripts and outputs nobody reads any more, on code mode's own timer. The scripts are held weakly, so a
 *  bridge nobody stopped (a test's) does not stay reachable through the timer. */
internal class ClientScriptSweep(scripts: ClientScripts, private val log: LogSink) : Runnable {
    private val scripts = WeakReference(scripts)

    @Volatile private var running: ScheduledFuture<*>? = null

    fun start() {
        running = CodeModeSweeps.every(INTERVAL, INTERVAL, this)
    }

    fun stop() {
        running?.cancel(false)
    }

    override fun run() {
        val live = scripts.get() ?: return stop()
        Cancellables.runCatchingBestEffort { live.sweep() }.exceptionOrNull()?.let { failure ->
            log("[code-mode] client script sweep failed (${SafeFailureText.render(failure)}); the next tries again\n")
        }
    }
}

// Often enough that a script left by a killed client gives its slot back within half an hour.
private val INTERVAL = 10.minutes
