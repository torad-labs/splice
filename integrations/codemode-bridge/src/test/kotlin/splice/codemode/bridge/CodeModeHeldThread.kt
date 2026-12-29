package splice.codemode.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A thread a test expects to stop at a lock another thread holds. */
internal object CodeModeHeldThread {
    /** A daemon thread for [action], not started yet; what [action] throws lands in [failure]. */
    fun daemon(failure: AtomicReference<Throwable?>, action: Runnable): Thread = Thread(action).apply {
        isDaemon = true
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> failure.set(error) }
    }

    /** Returns once [thread] waits for a lock; fails with [problem] when it has not within [waitMillis]. */
    fun await(thread: Thread, problem: String, waitMillis: Long = 10_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
        while (thread.isAlive && thread.state != Thread.State.WAITING) {
            if (System.nanoTime() >= deadline) break
            Thread.onSpinWait()
        }
        assertEquals(Thread.State.WAITING, thread.state, problem)
    }
}
