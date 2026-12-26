// NEW: V4-220 item 4 — `splice upgrade`'s restart lets a compaction in flight finish first. The release
// activates AFTER the idle wait, and a compaction that starts meanwhile is the one turn a restart must
// not cut; the console runs this very restart (its upgrade is `splice upgrade` out of process), so this
// is where "an upgrade from the console never costs a compaction" is held.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.nio.file.Files
import java.nio.file.Path

private const val VERSION = "9.9.9"

class UpgradeDaemonRestartTest {

    private val lines = mutableListOf<String>()
    private val compaction = InflightRead.Count(1, listOf(CompactionSlot("claudex", 1_000)))
    private var reads = ArrayDeque<InflightRead>()
    private var unreadAtRestart = -1
    private var verbRestarts = 0
    private var unitRestarts = 0

    /** What /health says, whether systemd delivers the signal for a next daemon, whether the launcher answers it, and
     *  whether that daemon's heads come up. */
    private var serving = DaemonHealth(VERSION, ready = true)
    private var signals = true
    private var rolls = true
    private var rolledReady = true

    /** How many more looks find a daemon that handed over still running. */
    private var predecessorLooks = 0
    private var predecessorAtRestart = -1

    /** A unit that runs [unitJar] and is active when [active]; what replaces its daemon, the signal to its launcher or
     *  its whole restart, records what was still unread. */
    private fun process(unitJar: Path, active: Boolean) = UpgradeProcess { cmd, _ ->
        when (cmd.getOrNull(2)) {
            "show" -> UpgradeExit(0, "java -jar $unitJar daemon")
            "is-active" -> UpgradeExit(0, if (active) "active\n" else "inactive\n")
            "kill" -> signalled()
            "restart" -> UpgradeExit(0, "").also {
                unitRestarts++
                predecessorAtRestart = predecessorLooks
                replaced(pid = 303L)
            }
            else -> UpgradeExit(0, "")
        }
    }

    private fun signalled(): UpgradeExit {
        if (signals && rolls) replaced(pid = 202L, ready = rolledReady)
        return UpgradeExit(if (signals) 0 else 1, "")
    }

    private fun replaced(pid: Long, ready: Boolean = true) {
        unreadAtRestart = reads.size
        serving = DaemonHealth(VERSION, ready = ready, pid = pid, launcher = "shim-35")
    }

    /** An install that activated a release whose launcher is shim-35 under a daemon that [launcher] started. */
    private fun activated(home: Path, launcher: String): Path {
        Files.writeString(home.resolve("splice-launch"), "#!/bin/sh\nSPLICE_SHIM_VERSION=\"shim-35\"\n")
        serving = DaemonHealth("0.7.3", ready = true, pid = 101L, launcher = launcher)
        return home.resolve("splice.jar")
    }

    private fun daemon(jar: Path, active: Boolean = true) = UpgradeDaemon(
        TerminalOutput { lines += it },
        process(jar, active),
        { reads.removeFirstOrNull() ?: InflightRead.Count(0) },
        restartVerb = {
            verbRestarts++
            unreadAtRestart = reads.size
            true
        },
        status = DaemonStatusRead(health = { serving }, alive = { pid -> pid == 101L && predecessorLooks-- > 0 }),
        pacing = UpgradePacing(pollMs = 1, confirmPollMs = 1),
        userUnit = "splice.service",
    )

    /** RED before V4-220 (as UpgradeCommandTest's arm, 2026-09-25): the unit restarted with both compaction
     *  reads still unmade, "expected: <0> but was: <2>". */
    @Test
    fun `a compaction in flight is waited for before the unit restarts when --wait is requested`(@TempDir home: Path) {
        val jar = home.resolve("splice.jar")
        reads = ArrayDeque(listOf(compaction, compaction))
        val actual = daemon(jar).restart(jar, RestartTarget(VERSION), now = false, waitAll = true)
        assertEquals(DaemonRestarted.Serving, actual)
        assertEquals(0, unreadAtRestart, "the unit restarted while a compaction was in flight: $lines")
        assertTrue(lines.any { it.contains("waiting for 1 compaction (claudex") }, "$lines")
    }

    @Test
    fun `default unit restart hands over at once when only hands_over heads are compacting`(@TempDir home: Path) {
        val jar = activated(home, launcher = "shim-35")
        reads = ArrayDeque(listOf(compaction, compaction))
        val actual = daemon(jar).restart(jar, RestartTarget(VERSION), now = false, waitAll = false)
        assertEquals(DaemonRestarted.Serving, actual)
        assertEquals(1, unreadAtRestart, "default unit restart should not wait on hands_over heads: $lines")
        assertEquals(0, unitRestarts, "the daemon hands over, so the unit is not restarted whole: $lines")
    }

    /** A launcher from another build cannot start the next daemon beside its own, so the unit stops whole and a
     *  compaction on any head would be cut. */
    @Test
    fun `an upgrade that changes the launcher waits for every compaction before the unit restarts`(
        @TempDir home: Path,
    ) {
        val jar = activated(home, launcher = "shim-34")
        reads = ArrayDeque(listOf(compaction, compaction))
        val actual = daemon(jar).restart(jar, RestartTarget(VERSION), now = false)
        assertEquals(DaemonRestarted.Serving, actual)
        assertEquals(1 to 0, unitRestarts to unreadAtRestart, "the unit restarted over a compaction: $lines")
        assertTrue(lines.any { it.contains("waiting for 1 compaction (claudex") }, "$lines")
    }

    @Test
    fun `a hand-over that did not complete waits for every compaction before the unit restarts whole`(
        @TempDir home: Path,
    ) {
        val jar = activated(home, launcher = "shim-35")
        rolls = false
        reads = ArrayDeque(listOf(compaction, compaction, compaction))
        val actual = daemon(jar).restart(jar, RestartTarget(VERSION), now = false)
        assertEquals(DaemonRestarted.Serving, actual)
        assertEquals(1 to 0, unitRestarts to unreadAtRestart, "the unit restarted over a compaction: $lines")
    }

    /** The daemon that handed over closed its control server, so no read of /api/heads shows the compaction it kept. */
    @Test
    fun `a next daemon that never gets ready is not stopped while the previous one finishes its answers`(
        @TempDir home: Path,
    ) {
        val jar = activated(home, launcher = "shim-35")
        rolledReady = false
        predecessorLooks = 3
        val actual = daemon(jar).restart(jar, RestartTarget(VERSION), now = false)
        assertEquals(DaemonRestarted.Serving, actual)
        assertEquals(1, unitRestarts, "$lines")
        assertTrue(predecessorAtRestart <= 0, "the unit restarted over the previous daemon's answers: $lines")
        assertTrue(lines.any { "waiting for the previous daemon (pid 101)" in it }, "$lines")
    }

    @Test
    fun `a signal systemd could not deliver waits for every compaction before the unit restarts whole`(
        @TempDir home: Path,
    ) {
        val jar = activated(home, launcher = "shim-35")
        signals = false
        reads = ArrayDeque(listOf(compaction, compaction, compaction))
        val actual = daemon(jar).restart(jar, RestartTarget(VERSION), now = false)
        assertEquals(DaemonRestarted.Serving, actual)
        assertEquals(1 to 0, unitRestarts to unreadAtRestart, "the unit restarted over a compaction: $lines")
    }

    @Test
    fun `the restart verb's path waits too`(@TempDir home: Path) {
        val jar = home.resolve("splice.jar")
        reads = ArrayDeque(listOf(compaction))
        daemon(jar, active = false).restart(jar, RestartTarget(VERSION), now = false)
        assertEquals(1 to 0, verbRestarts to unreadAtRestart)
    }

    /** `--now` skips every wait, the compaction's included, as `splice restart --now` does. */
    @Test
    fun `--now restarts without waiting for a compaction`(@TempDir home: Path) {
        val jar = home.resolve("splice.jar")
        reads = ArrayDeque(listOf(compaction, compaction))
        daemon(jar).restart(jar, RestartTarget(VERSION), now = true)
        assertEquals(2, unreadAtRestart, "--now waited: $lines")
    }

    @Test
    fun `a unit whose ExecStart runs a symlinked bin splice supervises its own install and no other`(
        @TempDir root: Path,
    ) {
        val share = Files.createDirectories(root.resolve("home/.local/share/splice"))
        val releaseDir = Files.createDirectories(share.resolve("releases/$VERSION"))
        val realJar = Files.writeString(releaseDir.resolve("splice.jar"), "jar")
        val liveJar = Files.createSymbolicLink(share.resolve("splice.jar"), share.relativize(realJar))
        val liveLauncher = Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
        val bin = Files.createDirectories(root.resolve("home/.local/bin"))
        val link = Files.createSymbolicLink(bin.resolve("splice"), liveLauncher)

        val otherShare = Files.createDirectories(root.resolve("other/.local/share/splice"))
        val otherJar = Files.writeString(otherShare.resolve("splice.jar"), "other-jar")
        Files.writeString(otherShare.resolve("splice-launch"), "#!/bin/sh\n")

        val execStarts = listOf(
            "{ path=$link ; argv[]=$link daemon ; ignore_errors=no ; pid=0 ; code=(null) ; status=0/0 }",
            "{ path=/bin/sh ; argv[]=/bin/sh -c PATH=\"\$\$JAVA_HOME/bin:\$\$PATH\" " +
                "exec \"$link\" daemon ; status=0/0 }",
        )
        for (execStart in execStarts) {
            var unitRestarts = 0
            verbRestarts = 0
            val proc = UpgradeProcess { cmd, _ ->
                when (cmd.getOrNull(2)) {
                    "show" -> UpgradeExit(0, execStart)
                    "is-active" -> UpgradeExit(0, "active\n")
                    "restart" -> UpgradeExit(0, "").also { unitRestarts++ }
                    else -> UpgradeExit(0, "")
                }
            }
            val own = UpgradeDaemon(
                TerminalOutput { lines += it },
                proc,
                { InflightRead.Count(0) },
                restartVerb = {
                    verbRestarts++
                    true
                },
                status = DaemonStatusRead(health = { DaemonHealth(VERSION, ready = true) }),
                pacing = UpgradePacing(pollMs = 1, confirmPollMs = 1),
                userUnit = "splice.service",
            )
            assertEquals(DaemonRestarted.Serving, own.restart(liveJar, RestartTarget(VERSION), now = true))
            assertEquals(1 to 0, unitRestarts to verbRestarts, "symlinked unit was not recognized: $execStart")

            unitRestarts = 0
            verbRestarts = 0
            assertEquals(DaemonRestarted.Serving, own.restart(otherJar, RestartTarget(VERSION), now = true))
            assertEquals(0 to 1, unitRestarts to verbRestarts, "foreign install restarted host unit: $execStart")
        }
    }

    @Test
    fun `a supervised unit hands over via SIGHUP when launcher matches and falls back to restart when it differs`(
        @TempDir root: Path,
    ) {
        val share = Files.createDirectories(root.resolve("share"))
        val jar = Files.writeString(share.resolve("splice.jar"), "jar")
        val shim = Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\nSPLICE_SHIM_VERSION=\"shim-35\"\n")
        var serving = DaemonHealth("0.7.3", ready = true, pid = 101L, launcher = "shim-35")
        var hups = 0
        var restarts = 0
        var rollWorks = true
        val proc = UpgradeProcess { cmd, _ ->
            when (cmd.getOrNull(2)) {
                "show" -> UpgradeExit(0, "$shim daemon")
                "is-active" -> UpgradeExit(0, "active\n")
                "kill" -> UpgradeExit(0, "").also {
                    hups++
                    if (rollWorks) serving = DaemonHealth(VERSION, ready = true, pid = 202L, launcher = "shim-35")
                }
                "restart" -> UpgradeExit(0, "").also {
                    restarts++
                    serving = DaemonHealth(VERSION, ready = true, pid = 303L, launcher = "shim-35")
                }
                else -> UpgradeExit(0, "")
            }
        }
        val supervised = UpgradeDaemon(
            TerminalOutput { lines += it },
            proc,
            { InflightRead.Count(0) },
            restartVerb = { false },
            status = DaemonStatusRead(health = { serving }),
            pacing = UpgradePacing(pollMs = 1, confirmPollMs = 1),
            userUnit = "splice.service",
        )

        assertEquals(DaemonRestarted.Serving, supervised.restart(jar, RestartTarget(VERSION), now = true))
        assertEquals(1 to 0, hups to restarts, "same-shim unit should hand over without full restart")

        serving = DaemonHealth("0.7.3", ready = true, pid = 404L, launcher = "shim-34")
        hups = 0
        restarts = 0
        assertEquals(DaemonRestarted.Serving, supervised.restart(jar, RestartTarget(VERSION), now = true))
        assertEquals(0 to 1, hups to restarts, "different-shim unit must restart whole onto the new launcher")

        serving = DaemonHealth("0.7.3", ready = true, pid = 505L, launcher = "shim-35")
        rollWorks = false
        hups = 0
        restarts = 0
        assertEquals(DaemonRestarted.Serving, supervised.restart(jar, RestartTarget(VERSION), now = true))
        assertEquals(1 to 1, hups to restarts, "unanswered SIGHUP must fall back to full unit restart")

        // rolled back: the launcher matches the release put back, but the daemon under it only gives way to its own
        serving = DaemonHealth("0.8.0", ready = true, pid = 606L, launcher = "shim-35", wantsLauncher = "shim-43")
        rollWorks = true
        hups = 0
        restarts = 0
        assertEquals(DaemonRestarted.Serving, supervised.restart(jar, RestartTarget(VERSION), now = true))
        assertEquals(0 to 1, hups to restarts, "a daemon that cannot hand over is replaced by a full unit restart")
    }
}
