// The daemon log rolls at its size cap and survives a failed roll (external logrotate, read-only
// dir) without going silent. Lines are drained through AsyncFileIo's single FIFO lane via a latch.
package splice.app

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainTest {

    private val process = DaemonProcess()

    /** The file lane is one FIFO thread: a latch task submitted after N lines runs after them. */
    private fun drain() {
        val latch = CountDownLatch(1)
        AsyncFileIo.submit { latch.countDown() }
        check(latch.await(5, TimeUnit.SECONDS)) { "file lane did not drain" }
    }

    @Test
    fun `rotates at the cap - one rolled generation`(@TempDir tmp: Path) {
        val log = process.persistentLogger(tmp, maxBytes = 200)
        repeat(10) { log("x".repeat(60)) }
        drain()
        assertTrue(Files.exists(tmp.resolve("daemon.log.1")), "rotation past the cap must roll")
        assertTrue(Files.exists(tmp.resolve("daemon.log")), "a fresh file must be open after the roll")
    }
}
