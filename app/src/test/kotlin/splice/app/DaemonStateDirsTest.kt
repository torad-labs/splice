// NEW: v0.4.0 review — the daemon's first act on its state is to hold what splice owns at 0700
// (BootProtection.secureStateDirs, called before the lock is written). It held state/ and left the
// ROOT above it at the umask's 775, where the compact-stats files sit at 664; and nothing pinned the
// step at all, so a start that skipped it would have passed every test. V4-280: the start's own
// steps up to the lock are DaemonProcess.prepare, which runDaemon runs and the first test drives.
package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.LockOutcome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.storage.config.StatePaths
import splice.storage.io.DirectoryListing
import splice.storage.io.FilesListing
import java.io.IOException
import java.io.UncheckedIOException
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class DaemonStateDirsTest {

    private val process = DaemonProcess()
    private val protection = BootProtection(FilesListing)

    private fun mode(dir: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(dir))

    private fun openDir(dir: Path): Path {
        val created = Files.createDirectories(dir)
        Files.setPosixFilePermissions(created, PosixFilePermissions.fromString("rwxrwxr-x"))
        return created
    }

    /** V4-280: the start itself, not the two steps called one by one. Without secureStateDirs in it the
     *  state dir stays open; without secureConfig, splice.toml does. */
    @Test
    fun `the start holds an open state dir and an open splice toml owner-only before its lock - V4-280`(
        @TempDir tmp: Path,
    ) {
        val state = tmp.resolve("state")
        Files.setPosixFilePermissions(Files.createDirectories(state), PosixFilePermissions.fromString("rwxr-xr-x"))
        val config = tmp.resolve("config/splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, "[daemon]\nstate_dir = \"$state\"\n")
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-r--r--"))

        val start = process.prepare(EnvReader { if (it == "SPLICE_CONFIG") config.toString() else null })

        assertEquals(config, start.topologyPath)
        assertEquals(state.resolve("daemon.lock"), start.statePaths.daemonLockFile, "the lock it takes next")
        assertEquals("rwx------", mode(state))
        assertEquals("rw-------", mode(config))
        assertTrue(start.ownerOnlyLines.any { "rw-r--r--" in it }, "the log names splice.toml's old mode")
    }

    @Test
    fun `an open root splice chose and its state dir are tightened on start`(@TempDir home: Path) {
        val root = openDir(home.resolve(".splice"))
        val state = openDir(root.resolve("state"))
        Files.writeString(root.resolve("claudex-compact-stats.jsonl"), "{}\n")

        val open = protection.secureStateDirs(StatePaths(envReader = EnvReader { null }, homeDir = home))

        assertEquals(emptyList<String>(), open)
        assertEquals("rwx------", mode(root), "the root holds the compact-stats files")
        assertEquals("rwx------", mode(state))
    }

    @Test
    fun `the parent of a state dir the operator named is left as it was`(@TempDir tmp: Path) {
        val parent = openDir(tmp.resolve("operator-owned"))
        val state = parent.resolve("state")

        protection.secureStateDirs(StatePaths(baseOverride = state))

        assertEquals("rwxrwxr-x", mode(parent))
        assertEquals("rwx------", mode(state))
    }

    private fun openFile(file: Path): Path {
        Files.createDirectories(file.parent)
        Files.writeString(file, "[providers.ex.extra_headers]\nx-api-key = \"k\"\n")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        return file
    }

    // V4-278: V4-275 writes splice.toml and its backups 0600 from now on, but every install has ones an
    // older splice left at the umask, and they hold header secrets. Every start holds them owner-only.
    @Test
    fun `an open splice toml and its backups are owner-only after the start, the log naming the old mode - V4-278`(
        @TempDir home: Path,
    ) {
        val config = openFile(home.resolve(".config/splice/splice.toml"))
        val backup = openFile(home.resolve(".config/splice/splice.toml.bak-20260918T120000Z-0123456789ab"))
        val other = openFile(home.resolve(".config/splice/notes.txt"))
        val own = openFile(home.resolve(".config/splice/splice.toml.bak-2026-09-01"))

        val lines = protection.secureConfig(config)

        assertEquals("rw-------", mode(config))
        assertEquals("rw-------", mode(backup))
        assertEquals("rw-r--r--", mode(other), "a file that is not splice.toml or its backup is left alone")
        assertEquals("rw-r--r--", mode(own), "V4-284: a copy in no shape of splice's is the operator's")
        assertEquals(2, lines.size, "one line per file whose mode changed: $lines")
        assertTrue(lines.all { "rw-r--r--" in it }, "each line names the mode the file had: $lines")
        assertEquals(emptyList<String>(), protection.secureConfig(config), "a second start has nothing to say")
    }

    @Test
    fun `a symlinked splice toml tightens its target - V4-278`(@TempDir home: Path) {
        val target = openFile(home.resolve("dotfiles/splice.toml"))
        val link = home.resolve(".config/splice/splice.toml")
        Files.createDirectories(link.parent)
        Files.createSymbolicLink(link, target)

        val _ = protection.secureConfig(link)

        assertEquals("rw-------", mode(target))
        assertTrue(Files.isSymbolicLink(link), "the operator's link stays a link")
    }

    @Test
    fun `a splice toml the daemon cannot tighten leaves one warning, and the start goes on - V4-278`(
        @TempDir tmp: Path,
    ) {
        // zipfs without enablePosixFileAttributes keeps no POSIX modes: the mode cannot be held there.
        val zip = URI.create("jar:${tmp.resolve("config.zip").toUri()}")
        FileSystems.newFileSystem(zip, mapOf("create" to "true")).use { fs ->
            val config = fs.getPath("/splice.toml")
            Files.writeString(config, "[daemon]\n")

            val lines = protection.secureConfig(config)

            assertEquals(1, lines.size, "one warning: $lines")
            assertTrue("WARNING" in lines.single() && "splice.toml" in lines.single(), lines.single())
        }
    }

    /** An open splice.toml under a state dir the config names, and the environment that points at it. */
    private fun openConfig(tmp: Path): EnvReader {
        val state = Files.createDirectories(tmp.resolve("state"))
        val config = tmp.resolve("config/splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, "[daemon]\nstate_dir = \"$state\"\n")
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-r--r--"))
        return EnvReader { if (it == "SPLICE_CONFIG") config.toString() else null }
    }

    // V4-284 (4): Files.list throws UncheckedIOException when an entry cannot be read partway, which
    // escaped runCatchingCancellable and killed the start, against "a file that cannot be tightened
    // never stops the start".
    @Test
    fun `a backup listing that fails partway never stops the start - V4-284 (4)`(@TempDir tmp: Path) {
        val failing = DirectoryListing { throw UncheckedIOException(IOException("an entry vanished mid-read")) }

        val start = DaemonProcess(boundary = DaemonBoundary(failing)).prepare(openConfig(tmp))

        assertTrue(start.ownerOnlyLines.any { "could not be listed" in it }, "${start.ownerOnlyLines}")
    }

    // V4-284 (6): the owner-only step runs before the lock, so a start that loses the lock has already
    // changed modes, and it has no daemon.log of its own to say so in.
    @Test
    fun `a start that loses the lock still says what it made owner-only - V4-284 (6)`(@TempDir tmp: Path) {
        val start = process.prepare(openConfig(tmp))
        val lines = mutableListOf<String>()
        val err = TerminalOutput { lines += it }

        val lost = process.lockLost(start, LockOutcome.PEER_SERVING, LostLock(3096, 57_000L), err)

        assertTrue(lost)
        assertTrue(lines.first().contains("another splice daemon serves on :3096"), "$lines")
        assertTrue(lines.any { "rw-r--r--" in it }, "the mode splice.toml had is said: $lines")
    }
}
