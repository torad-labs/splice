// What a restart leaves alone in the two systemd unit folders: files and sockets another program or the person put
// there, and a working unit whose replacement could not be written. Driven against the stand-in user manager, which is a
// program on disk; what is running is asked of it as a person would, by command.
package splice.lifecycle.units

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat

private const val CONTROL = "splice-control.socket"
private const val HEAD = "splice-head-claudex.socket"
private const val STALE = "splice-head-old.socket"
private const val THEIRS = "[Socket]\nListenStream=127.0.0.1:4000\n"
private val TARGETS = mapOf("control" to ListenerSocketTarget(3096), "head-claudex" to ListenerSocketTarget(3099))

class ForeignUnitsTest {
    @TempDir
    lateinit var root: Path

    private val lines = mutableListOf<String>()
    private val manager by lazy { UserManagerStandIn(root) }
    private val units by lazy {
        SpliceUnits(manager.data, manager.config, manager.record, TerminalOutput { lines += it }, manager.command)
    }

    private fun sockets(cgroup: String = "0::/user.slice/term.scope\n") =
        ListenerSockets(units, TerminalOutput { lines += it }) { cgroup }

    private fun isActive(name: String): Boolean =
        ProcessBuilder(manager.command + listOf("is-active", "--quiet", name)).start().waitFor() == 0

    private fun place(folder: Path, name: String, text: String): Path =
        Files.writeString(Files.createDirectories(folder).resolve(name), text)

    /** A unit an earlier splice wrote into the person's own folder, with the record that says so. */
    private fun legacyUnit(): Path {
        val file = place(manager.config, DAEMON_UNIT_NAME, "[Service]\nExecStart=/old/splice daemon\n")
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
        Files.createDirectories(manager.record.parent)
        Files.writeString(manager.record, "$hash  $DAEMON_UNIT_NAME\n")
        return file
    }

    private fun lay() = units.lay(mapOf(DAEMON_UNIT_NAME to "# splice-owned unit\n".toByteArray()))

    /** RED before: any socket whose name looked like splice's was deleted. */
    @Test
    fun `a socket file splice did not write survives a restart`() {
        val theirs = place(manager.data, STALE, THEIRS)
        manager.activate(DAEMON_UNIT_NAME)

        sockets().prepare(DAEMON_UNIT_NAME, TARGETS)

        assertEquals(THEIRS, Files.readString(theirs))
        assertTrue(isActive(CONTROL), "splice's own sockets were not laid: $lines")
    }

    /** RED before: the person's own socket was stopped, and enabled again by name. */
    @Test
    fun `a socket the person overrides is neither stopped nor enabled`() {
        val theirs = place(manager.config, HEAD, THEIRS)
        manager.activate(DAEMON_UNIT_NAME)
        manager.activate(HEAD)

        sockets().prepare(DAEMON_UNIT_NAME, TARGETS)

        assertTrue(isActive(HEAD), "their socket was stopped: ${manager.heard()}")
        assertEquals(emptyList<String>(), manager.heard().filter { HEAD in it })
        assertEquals(THEIRS, Files.readString(theirs))
        assertTrue(lines.any { theirs.toString() in it }, "the restart did not name the file it left alone: $lines")
    }

    /** RED before: a unit whose name only starts like splice's was taken for it, and kept the ports from systemd. */
    @Test
    fun `a restart from another unit with a similar name still hands the ports over`() {
        manager.activate(DAEMON_UNIT_NAME)
        val similar = sockets("0::/user.slice/splice.service-backup.service\n")
        val within = sockets("0::/user.slice/$DAEMON_UNIT_NAME/worker\n")
        assertFalse(within.stopsDaemon(DAEMON_UNIT_NAME, TARGETS))

        similar.prepare(DAEMON_UNIT_NAME, TARGETS)

        assertTrue(isActive(CONTROL), "the ports were left to the daemon: $lines")
    }

    /** RED before: the working copy went although nothing had replaced it. */
    @Test
    fun `a unit whose replacement cannot be written keeps its working copy`() {
        val working = legacyUnit()
        place(root.resolve("data"), "systemd", "a file where splice's folder goes")

        lay()

        assertTrue(Files.exists(working), "the only unit was removed: $lines")
        assertEquals(0, ProcessBuilder("grep", "-q", "ExecStart", working.toString()).start().waitFor())
    }

    /** RED before: one failed removal was forgotten, and the old copy then overrode splice's for good. */
    @Test
    fun `an old copy that could not be removed is said and removed the next time`() {
        val old = legacyUnit()
        Files.setPosixFilePermissions(manager.config, PosixFilePermissions.fromString("r-xr-xr-x"))
        assumeFalse(Files.isWritable(manager.config), "this user can write anywhere")
        try {
            lay()
        } finally {
            Files.setPosixFilePermissions(manager.config, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        assertTrue(lines.any { "could not remove" in it && old.toString() in it }, "$lines")

        lay()

        assertFalse(Files.exists(old), "$lines")
        assertEquals(1, ProcessBuilder("test", "-e", manager.record.toString()).start().waitFor())
    }
}
