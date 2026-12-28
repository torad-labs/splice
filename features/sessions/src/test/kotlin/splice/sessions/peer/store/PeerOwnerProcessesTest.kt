package splice.sessions.peer.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** A peer registered from a harness records that harness as its owner, so its helper ends with it. Claude Code's
 *  native installer runs the harness from `~/.local/share/claude/versions/<version>`, so the executable's own name
 *  is a version number, and an updated install leaves the running one's link reading `<version> (deleted)`. */
class PeerOwnerProcessesTest {
    private val parent: Long = ProcessHandle.current().parent().orElseThrow().pid()

    private fun procWithParentExe(proc: Path, exe: String): PeerOwnerProcesses {
        val dir = Files.createDirectories(proc.resolve(parent.toString()))
        Files.createSymbolicLink(dir.resolve("exe"), Path.of(exe))
        return PeerOwnerProcesses(proc = proc)
    }

    @Test
    fun `a Claude Code harness run from its versioned install is the registration's owner`(@TempDir proc: Path) {
        val processes = procWithParentExe(proc, "/home/someone/.local/share/claude/versions/2.1.312")
        assertEquals(parent, processes.ancestor(setOf("codex", "claude"))?.pid)
    }

    @Test
    fun `a Claude Code harness whose version was replaced by an update is still the owner`(@TempDir proc: Path) {
        val processes = procWithParentExe(proc, "/home/someone/.local/share/claude/versions/2.1.312 (deleted)")
        assertEquals(parent, processes.ancestor(setOf("codex", "claude"))?.pid)
    }

    @Test
    fun `a harness installed under its own name is the owner`(@TempDir proc: Path) {
        val processes = procWithParentExe(proc, "/usr/local/bin/codex")
        assertEquals(parent, processes.ancestor(setOf("codex", "claude"))?.pid)
    }

    @Test
    fun `a versions folder that is not Claude Code's names no owner`(@TempDir proc: Path) {
        val processes = procWithParentExe(proc, "/opt/node/versions/2.1.312")
        assertNull(processes.ancestor(setOf("codex", "claude")))
    }

    @Test
    fun `agy and configured extra harness binaries are recognized as owners`(@TempDir proc: Path) {
        val agy = procWithParentExe(proc, "/home/someone/.local/bin/agy")
        val matched = agy.harnessAncestor()
        assertEquals("agy", matched?.program)
        assertEquals(parent, matched?.process?.pid)

        val extraDir = Files.createDirectories(proc.resolve("custom"))
        val customProc = procWithParentExe(extraDir, "/usr/local/bin/opencode")
        assertNull(customProc.harnessAncestor())
        val custom = customProc.harnessAncestor(setOf("opencode"))
        assertEquals("opencode", custom?.program)
        assertEquals(parent, custom?.process?.pid)
    }

    @Test
    fun `ancestors returns live kernel identities starting with the parent process`() {
        val ancestors = PeerOwnerProcesses().ancestors()
        assertEquals(parent, ancestors.firstOrNull()?.pid)
    }

    @Test
    fun `plain shells are rejected as harness programs`(@TempDir proc: Path) {
        val bashProc = procWithParentExe(proc, "/usr/bin/bash")
        for (shell in listOf("sh", "bash", "zsh", "fish", "dash", "/bin/bash", "-zsh")) {
            assertTrue(bashProc.isPlainShell(shell), "expected $shell to be treated as a plain shell")
        }
        assertFalse(bashProc.isPlainShell("agy"))
        assertFalse(bashProc.isPlainShell("opencode"))
        assertNull(bashProc.harnessAncestor(setOf("bash", "sh")))
        assertFalse("bash" in bashProc.harnessPrograms(setOf("bash", "opencode")))
        assertTrue("opencode" in bashProc.harnessPrograms(setOf("bash", "opencode")))
    }

    private fun writeProcEntry(
        proc: Path,
        pid: Long,
        exe: String,
        cmdline: String? = null,
        comm: String? = null,
    ) {
        val dir = Files.createDirectories(proc.resolve(pid.toString()))
        Files.createSymbolicLink(dir.resolve("exe"), Path.of(exe))
        cmdline?.let { Files.write(dir.resolve("cmdline"), it.toByteArray()) }
        comm?.let { Files.writeString(dir.resolve("comm"), "$it\n") }
    }

    @Test
    fun `multi-call seatd-pipe symlink resolves to seatd-pipe including deleted binary and comm fallback`(
        @TempDir proc: Path,
    ) {
        val symlinkProc = Files.createDirectories(proc.resolve("seatd-pipe-symlink"))
        writeProcEntry(
            symlinkProc,
            parent,
            "/home/someone/.local/lib/seatd/seatd",
            "/home/someone/.local/bin/seatd-pipe\u0000--acp\u0000",
            "seatd-pipe",
        )
        val matched = PeerOwnerProcesses(proc = symlinkProc).harnessAncestor(setOf("seatd-pipe"))
        assertEquals("seatd-pipe", matched?.program)
        assertEquals(parent, matched?.process?.pid)

        val deletedProc = Files.createDirectories(proc.resolve("seatd-pipe-deleted"))
        writeProcEntry(
            deletedProc,
            parent,
            "/home/someone/.local/lib/seatd/seatd (deleted)",
            "/home/someone/.local/bin/seatd-pipe\u0000--acp\u0000",
        )
        val matchedDeleted = PeerOwnerProcesses(proc = deletedProc).harnessAncestor(setOf("seatd-pipe"))
        assertEquals("seatd-pipe", matchedDeleted?.program)
        assertEquals(parent, matchedDeleted?.process?.pid)

        val commProc = Files.createDirectories(proc.resolve("seatd-pipe-comm"))
        writeProcEntry(commProc, parent, "/home/someone/.local/lib/seatd/seatd", comm = "seatd-pipe")
        val matchedComm = PeerOwnerProcesses(proc = commProc).harnessAncestor(setOf("seatd-pipe"))
        assertEquals("seatd-pipe", matchedComm?.program)
        assertEquals(parent, matchedComm?.process?.pid)
    }

    @Test
    fun `seatd daemon and spoofed binaries are rejected while nested seatd-pipe prefers nearest acp process`(
        @TempDir proc: Path,
    ) {
        val daemonProc = Files.createDirectories(proc.resolve("seatd-daemon"))
        writeProcEntry(
            daemonProc,
            parent,
            "/home/someone/.local/lib/seatd/seatd",
            "/home/someone/.local/lib/seatd/seatd\u0000daemon\u0000--seat-reader\u0000",
            "seatd",
        )
        assertNull(PeerOwnerProcesses(proc = daemonProc).harnessAncestor(setOf("seatd-pipe")))

        val spoofProc = Files.createDirectories(proc.resolve("spoof-bash"))
        writeProcEntry(
            spoofProc,
            parent,
            "/usr/bin/bash",
            "/home/someone/.local/bin/seatd-pipe\u0000--acp\u0000",
            "seatd-pipe",
        )
        assertNull(PeerOwnerProcesses(proc = spoofProc).harnessAncestor(setOf("seatd-pipe")))

        val grandparent = ProcessHandle.current().parent().flatMap { it.parent() }.orElse(null)?.pid()
        if (grandparent != null) {
            val nestedProc = Files.createDirectories(proc.resolve("nested-seatd-pipe"))
            writeProcEntry(
                nestedProc,
                grandparent,
                "/home/someone/.local/lib/seatd/seatd",
                "/home/someone/.local/bin/seatd-pipe\u0000--program\u0000claude-pipe\u0000",
            )
            writeProcEntry(
                nestedProc,
                parent,
                "/home/someone/.local/lib/seatd/seatd",
                "/home/someone/.local/bin/seatd-pipe\u0000--acp\u0000",
            )
            val nearest = PeerOwnerProcesses(proc = nestedProc).harnessAncestor(setOf("seatd-pipe"))
            assertEquals("seatd-pipe", nearest?.program)
            assertEquals(parent, nearest?.process?.pid)
        }
    }

    @Test
    fun `a seatd-pipe that only holds a command in a seat is no Desktop bridge`(@TempDir proc: Path) {
        val bridges = mapOf("agy" to "seatd-pipe")
        fun matched(name: String, vararg flags: String): String? {
            val dir = Files.createDirectories(proc.resolve(name))
            val cmdline = (listOf("seatd-pipe") + flags).joinToString("\u0000", postfix = "\u0000")
            writeProcEntry(dir, parent, "/home/someone/.local/lib/seatd/seatd-pipe", cmdline)
            return PeerOwnerProcesses(proc = dir).harnessAncestor(enclosingOwners = bridges)?.program
        }

        assertNull(matched("seat", "--group", "checks", "--kind", "worker", "--", "opencode", "--acp"))
        assertNull(matched("other-program", "--program", "claude", "--", "desktop"))
        assertEquals("seatd-pipe", matched("acp", "--acp"))
        assertEquals("seatd-pipe", matched("agy", "--agy"))
        val versioned = Files.createDirectories(proc.resolve("versioned"))
        val exe = "/home/someone/.local/lib/seatd/seatd-pipe.ce760213 (deleted)"
        writeProcEntry(versioned, parent, exe, "seatd-pipe\u0000--agy\u0000")
        val child = ProcessHandle.current().pid()
        writeProcEntry(versioned, child, "/home/someone/.local/bin/agy")
        val processes = PeerOwnerProcesses(proc = versioned)
        val agy = checkNotNull(processes.capture(child))
        val launcher = checkNotNull(processes.capture(parent))
        assertEquals(launcher, processes.harnessAncestor(enclosingOwners = bridges)?.process)
        assertEquals(launcher, processes.desktopParent(agy))
        assertNull(processes.desktopParent(agy.copy(procStart = "stale")))
        Files.writeString(versioned.resolve("$parent/cmdline"), "seatd-pipe\u0000--\u0000other\u0000--agy\u0000")
        assertNull(processes.desktopParent(agy))
        assertEquals("seatd-pipe", matched("desktop", "--program", "desktop", "--group", "desktop", "claude"))
    }

    @Test
    fun `zombie processes and orphaned pipe helpers are not live owners`(@TempDir proc: Path) {
        val liveOwner = checkNotNull(PeerOwnerProcesses().capture(parent))

        val zombieProc = Files.createDirectories(proc.resolve("zombie"))
        val zombieDir = Files.createDirectories(zombieProc.resolve(parent.toString()))
        Files.createSymbolicLink(zombieDir.resolve("exe"), Path.of("/usr/local/bin/claude"))
        val zombieChecker = PeerOwnerProcesses(proc = zombieProc)
        val stat = zombieDir.resolve("stat")
        Files.writeString(stat, "$parent (a) Z 1) S 1\n")
        assertTrue(zombieChecker.live(liveOwner))
        for (state in listOf('Z', 'X', 'x')) {
            Files.writeString(stat, "$parent (a) S 1) $state 1\n")
            assertTrue(zombieChecker.isZombie(parent))
            assertNull(zombieChecker.capture(parent))
            assertFalse(zombieChecker.live(liveOwner))
        }

        for (helper in listOf("cat", "sleep", "tail", "tee")) {
            val helperProc = Files.createDirectories(proc.resolve("helper-$helper"))
            val helperDir = Files.createDirectories(helperProc.resolve(parent.toString()))
            Files.createSymbolicLink(helperDir.resolve("exe"), Path.of("/usr/bin/$helper"))
            val checker = PeerOwnerProcesses(proc = helperProc)
            assertTrue(checker.isOrphanHelper(parent), "expected $helper to be treated as orphan helper")
            assertNull(checker.capture(parent), "expected $helper capture to return null")
            assertFalse(checker.live(liveOwner), "expected $helper owner to be treated as dead")
        }
    }
}
