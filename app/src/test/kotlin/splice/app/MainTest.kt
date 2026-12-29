// The daemon log rolls at its size cap. DaemonLogTest holds what a failed roll does.
package splice.app

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path

class MainTest {
    private val process = DaemonProcess()

    @Test
    fun `rotates at the cap - one rolled generation`(@TempDir tmp: Path) {
        val log = process.persistentLogger(tmp, maxBytes = 200)
        repeat(10) { log("x".repeat(60)) }
        assertTrue(AsyncFileIo.drain(), "the file lane did not drain")
        assertTrue(Files.exists(tmp.resolve("daemon.log.1")), "rotation past the cap must roll")
        assertTrue(Files.exists(tmp.resolve("daemon.log")), "a fresh file must be open after the roll")
    }
}
