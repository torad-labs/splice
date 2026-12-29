// DR-68 absence-class arms for the log display surfaces: an UNREADABLE log used to render as a
// silently blank dashboard/`splice logs` tail. The class law (display flavor): degrading to empty is
// allowed only for PROVEN absence; access-indeterminate must be said in-band, because the log itself
// is the reporting channel. The boot-log arms stay with DaemonSpawn in app (BootLogAbsenceTest).
package splice.diagnostics.logs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class LogSurfaceAbsenceTest {

    // DR-68 redo (codex adversarial probe): the once-per-episode latch must re-arm on ANY healthy
    // stat — a zero-byte log is a healthy read, not a continuing unreadable episode. The pre-redo
    // `size > 0` guard (the DR-63 isNotEmpty scar reintroduced) warned once across
    // denied → healthy-empty → denied instead of once per denied episode.
    @Test
    fun `a healthy zero-byte stat re-arms the follow latch`(@TempDir tmp: Path) {
        val dir = Files.createDirectories(tmp.resolve("logs"))
        val log = dir.resolve("daemon.log")
        Files.writeString(log, "x\n")
        val said = mutableListOf<String>()
        val follow = LogFollow(log, LogFileSource(log), TerminalOutput { said += it })
        follow.start(1)
        assertEquals(listOf("x"), said)

        val firstEpisode = denied(dir) {
            follow.poll()
            follow.poll()
            said.drain()
        }
        assertTrue(firstEpisode.last().contains("unreadable"), "episode 1 warns: $firstEpisode")
        assertEquals(2, firstEpisode.size, "the episode stays latched: $firstEpisode")

        Files.writeString(log, "")
        follow.poll()
        assertEquals(emptyList<String>(), said.drain())

        val secondEpisode = denied(dir) {
            follow.poll()
            said.drain()
        }
        assertTrue(secondEpisode.single().contains("unreadable"), "a healthy empty log warns again: $secondEpisode")
    }

    private fun MutableList<String>.drain(): List<String> = toList().also { clear() }

    private fun <T> denied(dir: Path, block: () -> T): T {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"))
        return try {
            block()
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        }
    }
}
