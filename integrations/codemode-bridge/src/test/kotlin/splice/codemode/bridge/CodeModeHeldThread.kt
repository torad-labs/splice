package splice.codemode.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import java.util.concurrent.TimeUnit

/** A thread a test expects to stop at a lock another thread holds. */
internal object CodeModeHeldThread {
    fun await(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (thread.isAlive && thread.state != Thread.State.WAITING) {
            if (System.nanoTime() >= deadline) break
            Thread.onSpinWait()
        }
        assertEquals(Thread.State.WAITING, thread.state)
    }
}
