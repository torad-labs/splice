// When splice can't start, it says why: an empty boot log is said and daemon.log is named; a boot log with the reason
// prints its tail.
package splice.lifecycle.start

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

private const val GIANT_LINE = 8 * 1024 * 1024

class BootLogReasonTest {

    @Test
    fun `an empty boot log says the daemon left no reason there and names daemon-log`(@TempDir tmp: Path) {
        val logs = Files.createDirectories(tmp.resolve(".splice").resolve("logs"))
        Files.writeString(logs.resolve("daemon-boot.log"), "")

        val printed = BootLogRig.printedFrom(tmp)

        assertFalse(printed.contains("last boot output"), "a header over an empty boot log: $printed")
        assertTrue(printed.contains("left no reason"), printed)
        assertTrue(printed.contains(logs.resolve("daemon.log").toString()), "daemon.log is named: $printed")
    }

    @Test
    fun `a boot log holding the reason prints its tail as before`(@TempDir tmp: Path) {
        val logs = Files.createDirectories(tmp.resolve(".splice").resolve("logs"))
        val reason = "[daemon] control plane could not bind :47360 (Address already in use); another owns it, exiting"
        Files.writeString(logs.resolve("daemon-boot.log"), "$reason\n")

        val printed = BootLogRig.printedFrom(tmp)

        assertTrue(printed.contains("last boot output"), printed)
        assertTrue(printed.contains("Address already in use"), printed)
    }

    /** RED before: the whole log was read for its last lines, and a giant line was printed whole. */
    @Test
    fun `a boot that printed one giant line still ends with its reason`(@TempDir tmp: Path) {
        val logs = Files.createDirectories(tmp.resolve(".splice").resolve("logs"))
        val noisy = "head -c $GIANT_LINE /dev/zero | tr '\\0' x; echo; echo 'Address already in use'"
        val boot = ProcessBuilder("/bin/sh", "-c", noisy)
            .redirectOutput(logs.resolve("daemon-boot.log").toFile()).start()
        assertEquals(0, boot.waitFor())

        val printed = BootLogRig.printedFrom(tmp)

        assertTrue(printed.length < GIANT_LINE, "the whole line was printed: ${printed.length} characters")
        assertEquals("Address already in use", printed.trimEnd().lines().last())
    }
}
