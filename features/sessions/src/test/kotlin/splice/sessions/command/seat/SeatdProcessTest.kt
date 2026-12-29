// NEW: Dec 29, 2026: the `seatd` process behind `splice session`: what it prints is read however busy this program is,
// and it does not outlive the command that ran it.
package splice.sessions.command.seat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// Far past what either command takes, so only one that never ends reaches it.
private const val DEADLINE_SECONDS = 30L

class SeatdProcessTest {
    @TempDir
    lateinit var dir: Path

    private val list = """{"ok":true,"command":"list","result":{"seats":[{"seat":"worker-1"}]}}"""

    @Test
    fun `a seatd that says much on stderr is read while the shared pool is busy`() {
        val busy = CountDownLatch(1)
        repeat(ForkJoinPool.getCommonPoolParallelism()) { ForkJoinPool.commonPool().execute { busy.await() } }
        try {
            // More than a pipe holds, so seatd cannot go on until it is read.
            val script = "/usr/bin/head -c 1000000 /dev/zero >&2\necho '$list'"
            val ran = FutureTask { SeatdMachine(dir).session(script, "list") }
            Thread.ofVirtual().start(ran)
            assertEquals(0, ran.get(DEADLINE_SECONDS, TimeUnit.SECONDS).code)
        } finally {
            busy.countDown()
        }
    }

    @Test
    fun `an interrupted command ends the seatd it started`() {
        val pidFile = dir.resolve("seatd.pid")
        // The name appears once the pid is whole in it.
        val script = "echo \$\$ > $pidFile.part\n/bin/mv $pidFile.part $pidFile\nexec /bin/sleep 600"
        val ran = FutureTask { SeatdMachine(dir).session(script, "list") }
        val command = Thread.ofPlatform().start(ran)
        val seatd = started(pidFile)
        try {
            command.interrupt()
            val _ = seatd.onExit().get(DEADLINE_SECONDS, TimeUnit.SECONDS)
            assertEquals(SEATD_EXEC_FAILED, ran.get(DEADLINE_SECONDS, TimeUnit.SECONDS).code)
        } finally {
            val _ = seatd.destroyForcibly()
        }
    }

    /** The process whose pid [pidFile] names, once it does. */
    private fun started(pidFile: Path): ProcessHandle {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS)
        while (!Files.exists(pidFile)) {
            check(System.nanoTime() < deadline) { "seatd did not start" }
            Thread.onSpinWait()
        }
        return ProcessHandle.of(Files.readString(pidFile).trim().toLong()).orElseThrow()
    }
}
