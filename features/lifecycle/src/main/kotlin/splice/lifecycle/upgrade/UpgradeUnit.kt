// NEW: V4-220 item 4 (2026-09-25) — the host's user unit as `splice upgrade`'s restart sees it, moved
// out of UpgradeDaemon.restart unchanged when that method took the compaction wait.
package splice.lifecycle.upgrade

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path

private val EXEC_PATH_FIELD = Regex("""\bpath=([^;\n]+?) ;""")
private val QUOTED_ABS_PATH = Regex(""""(/[^"\n]+)"|'(/[^'\n]+)'""")
private val WHITESPACE = Regex("""\s+""")
private val SHIM_MARKER = Regex("""SPLICE_SHIM_VERSION="([^"]+)"""")

/** The unit named [userUnit] (V4-176: from the knob layer; splice does not own it and cannot assume one
 *  is there), asked through systemctl. */
internal class UpgradeUnit(val userUnit: String, private val process: UpgradeProcess) {

    /** The unit supervises this install when its ExecStart names [liveJar], the splice-launch installed beside it,
     *  or a symlink (such as `~/.local/bin/splice`) resolving to either, AND it is active, so the daemon on the
     *  port is its process: a loaded but inactive unit means a daemon started by hand, and an install under another
     *  share dir (a second copy, a test home) never restarts someone else's unit. */
    fun supervises(liveJar: Path): Boolean = namesInstall(liveJar) && active()

    /** Whether the user manager currently reports [userUnit] as active. */
    fun active(): Boolean = systemctl("is-active", userUnit).stdout.trim() == "active"

    /** A supervisor known to have run this install may now be failed. Its command must still be ours. */
    fun namesInstall(liveJar: Path): Boolean {
        val unit = systemctl("show", "-p", "ExecStart", "--value", userUnit)
        return unit.code == 0 && namesInstall(unit.stdout, liveJar)
    }

    /** Clears failed/start-limit state before restarting a previously active unit that a candidate broke. */
    fun resetFailed() {
        systemctl("reset-failed", userUnit)
    }

    /** Signals the unit's supervising launcher with SIGHUP so the next daemon starts beside the running one. */
    fun roll(): Boolean =
        signal("--kill-whom=main") || signal("--kill-who=main")

    /** Restarts the unit; its stop is the daemon's own drain. */
    fun restart() {
        systemctl("restart", userUnit, inherit = true)
    }

    /** A listener handover has already stopped the service. A queued connection may have started it again. */
    fun start() {
        systemctl("start", userUnit, inherit = true)
    }

    /** The launcher generation embedded in the `splice-launch` beside [liveJar], or null when absent. */
    fun shimVersion(liveJar: Path): String? {
        val shim = liveJar.resolveSibling(SHIM_ASSET)
        if (!Files.isRegularFile(shim)) return null
        return Cancellables.runCatchingBestEffort {
            Files.readAllLines(shim).firstNotNullOfOrNull { line -> SHIM_MARKER.matchEntire(line)?.groupValues?.get(1) }
        }.onFailure { HandledFailures.record("upgrade_unit.read_shim_version", it) }.getOrNull()
    }

    private fun signal(who: String): Boolean =
        systemctl("kill", who, "--signal=HUP", userUnit).code == 0

    private fun systemctl(vararg args: String, inherit: Boolean = false): UpgradeExit =
        process(listOf("systemctl", "--user") + args, inherit)

    private fun namesInstall(execStart: String, liveJar: Path): Boolean {
        val owned = listOf(liveJar, liveJar.resolveSibling(SHIM_ASSET))
        val candidates = candidatePaths(execStart)
        if (owned.any { it in candidates }) return true
        val realOwned = owned.mapNotNull(::realPathOf).toSet()
        return realOwned.isNotEmpty() && candidates.any { candidate -> realPathOf(candidate) in realOwned }
    }

    private fun candidatePaths(execStart: String): Set<Path> = buildSet {
        EXEC_PATH_FIELD.findAll(execStart).forEach { parseAbsPath(it.groupValues[1])?.let(::add) }
        QUOTED_ABS_PATH.findAll(execStart).forEach { match ->
            parseAbsPath(match.groupValues[1].ifEmpty { match.groupValues[2] })?.let(::add)
        }
        execStart.split(WHITESPACE).forEach { token ->
            parseAbsPath(token.trim('{', '}', ';', '"', '\''))?.let(::add)
        }
    }

    private fun parseAbsPath(raw: String): Path? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("/")) return null
        return Cancellables.runCatchingBestEffort { Path.of(trimmed) }
            .onFailure { HandledFailures.record("upgrade_unit.parse_exec_path", it) }
            .getOrNull()
    }

    private fun realPathOf(path: Path): Path? {
        if (!Files.exists(path)) return null
        return Cancellables.runCatchingBestEffort { path.toRealPath() }
            .onFailure { HandledFailures.record("upgrade_unit.real_path", it) }
            .getOrNull()
    }
}
