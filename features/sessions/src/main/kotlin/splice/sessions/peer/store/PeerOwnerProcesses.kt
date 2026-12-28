package splice.sessions.peer.store

import splice.core.process.LinuxProcStat
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.registry.PidIdentity
import splice.sessions.registry.ProcPidIdentity
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

// why: a registration runs a handful of processes below its harness; match the existing Codex hook's bounded walk.
private const val PEER_OWNER_ANCESTORS = 16

/** Built-in harness executable names recognized for automatic owner-bound peer registration. */
private val BUILTIN_HARNESS_PROGRAMS: Set<String> = setOf("codex", "claude", "agy")

/** Interactive/login shells that are never a harness owner: binding to them would either retire too early or leak. */
private val PLAIN_SHELL_PROGRAMS: Set<String> = setOf("sh", "bash", "zsh", "fish", "dash")

/** Short-lived pipe/helper utilities that must never hold a peer slot after their parent harness dies. */
private val ORPHAN_HELPER_PROGRAMS: Set<String> = setOf("cat", "sleep", "tail", "tee")

// The seatd installer keeps each running launcher at seatd-pipe.<short commit> across upgrades.
private val VERSIONED_PIPE = Regex("""seatd-pipe\.[0-9a-f]{8}""")

private val DESKTOP_PROGRAM_FLAG: List<String> = listOf("--program", "desktop")

/** Linux `/proc/<pid>/stat` process state characters for dead or zombie processes. */
private val ZOMBIE_STATES: Set<Char> = setOf('Z', 'X', 'x')

/** Multi-call binaries whose symlink invocation name (`argv[0]` / `comm`) identifies the role.
 *  Gated on the kernel-verified `exe` basename so untrusted binaries cannot spoof harness names and
 *  a long-lived `seatd` daemon (invoked as `seatd`) is never mistaken for `seatd-pipe`. */
private val MULTICALL_BINARIES: Map<String, Set<String>> = mapOf(
    "seatd" to setOf("seatd-pipe"),
)

/** A matched harness ancestor: its normalized executable name and kernel-verified process identity. */
public data class OwnedHarness(val program: String, val process: NativeProcess, val launcher: NativeProcess? = null)

/** Native ancestry and kernel identity, independent of the detached helper or the daemon that starts it. */
public class PeerOwnerProcesses(
    private val identity: PidIdentity = ProcPidIdentity(),
    private val proc: Path = Path.of("/proc"),
    private val caller: ProcessHandle = ProcessHandle.current(),
) {
    /** Built-in harness binary names (`claude`, `codex`, `agy`) plus non-shell [extra] binary names. */
    public fun harnessPrograms(extra: Set<String> = emptySet()): Set<String> =
        BUILTIN_HARNESS_PROGRAMS + extra.filterNot(::isPlainShell)

    /** True when [program] names a plain shell (`sh`, `bash`, `zsh`, `fish`, `dash`) rather than a harness. */
    public fun isPlainShell(program: String): Boolean {
        val base = program.trim().substringAfterLast('/').removePrefix("-").lowercase()
        return base in PLAIN_SHELL_PROGRAMS
    }

    /** Nearest harness process, unless its [enclosingOwners] entry names the process that launched it. */
    public fun harnessAncestor(
        extra: Set<String> = emptySet(),
        enclosingOwners: Map<String, String> = emptyMap(),
    ): OwnedHarness? {
        val programs = harnessPrograms(extra)
        return generateSequence(caller.parent().orElse(null)) { it.parent().orElse(null) }
            .take(PEER_OWNER_ANCESTORS)
            .firstNotNullOfOrNull { handle ->
                val name = program(handle.pid())
                    ?.takeIf { it in programs || isBridge(handle.pid(), it, enclosingOwners.values) }
                    ?: return@firstNotNullOfOrNull null
                val owner = capture(handle) ?: return@firstNotNullOfOrNull null
                val nearest = OwnedHarness(name, owner)
                enclosingOwners[name]?.let { bridge -> enclosing(handle, nearest, bridge, programs) } ?: nearest
            }
    }

    private fun enclosing(
        handle: ProcessHandle,
        nearest: OwnedHarness,
        bridge: String,
        programs: Set<String>,
    ): OwnedHarness {
        val parent = handle.parent().orElse(null) ?: return nearest
        val launcher = capture(parent) ?: return nearest
        val above = program(parent.pid())
        return when {
            above == bridge && isBridge(parent.pid(), bridge, listOf(bridge)) -> OwnedHarness(bridge, launcher)
            above in programs -> nearest
            else -> nearest.copy(launcher = launcher)
        }
    }

    /** Whether [pid], running [program], is one of [bridges] with a Desktop session speaking through it: `seatd-pipe`
     *  also holds any command in a seat, and such a seat is no session's harness. Only the flags before `--` are its
     *  own: `--agy` or `--acp` (the Gemini shim, by seatd's age) or `--program desktop` (the managed Code-tab launcher). */
    private fun isBridge(pid: Long, program: String, bridges: Collection<String>): Boolean {
        if (program !in bridges) return false
        val flags = ProcInvokedName(proc).arguments(pid).takeWhile { it != "--" }
        return "--agy" in flags || "--acp" in flags || flags.windowed(2).any { it == DESKTOP_PROGRAM_FLAG }
    }

    /** Older Desktop sessions registered agy itself. Only its live direct launcher can own its native inbox. */
    internal fun desktopParent(child: NativeProcess): NativeProcess? {
        val parent = ProcessHandle.of(child.pid).flatMap { it.parent() }.orElse(null) ?: return null
        val bridge = "seatd-pipe"
        val desktop = program(parent.pid()) == bridge && isBridge(parent.pid(), bridge, listOf(bridge))
        if (!desktop) return null
        return if (program(child.pid) == "agy" && live(child)) capture(parent.pid()) else null
    }

    /** The nearest actual ancestor with a recognized executable; an unknown shell remains an unowned registration. */
    public fun ancestor(programs: Set<String>): NativeProcess? =
        generateSequence(caller.parent().orElse(null)) { it.parent().orElse(null) }
            .take(PEER_OWNER_ANCESTORS)
            .firstOrNull { program(it.pid()) in programs }
            ?.let(::capture)

    /** Live kernel identities of ancestor processes, nearest first (bounded by [PEER_OWNER_ANCESTORS]). */
    public fun ancestors(): List<NativeProcess> =
        generateSequence(caller.parent().orElse(null)) { it.parent().orElse(null) }
            .take(PEER_OWNER_ANCESTORS)
            .mapNotNull(::capture)
            .toList()

    /** Capture a live pid's whole kernel identity; unknown, zombie, or orphan-helper pids return null. */
    public fun capture(pid: Long): NativeProcess? =
        if (pid <= 0L || isDeadOrOrphan(pid)) {
            null
        } else {
            ProcessHandle.of(pid).orElse(null)?.let(::capture)
        }

    /** All three parts must still identify this live non-zombie, non-orphan-helper process. */
    public fun live(owner: NativeProcess): Boolean =
        !isDeadOrOrphan(owner.pid) && capture(owner.pid) == owner

    private fun isDeadOrOrphan(pid: Long): Boolean = isZombie(pid) || isOrphanHelper(pid)

    /** True when `/proc/<pid>/stat` reports a zombie or dead process state (`Z`/`X`). */
    internal fun isZombie(pid: Long): Boolean {
        val statFile = proc.resolve(pid.toString()).resolve("stat")
        if (!Files.isRegularFile(statFile)) return false
        val stat = try {
            LinuxProcStat(Files.readAllBytes(statFile))
        } catch (failure: IOException) {
            HandledFailures.record("peer_owner_processes.read_stat", failure, LogSink {})
            return true
        }
        return stat.state in ZOMBIE_STATES
    }

    /** True when [pid] executes an orphaned pipe/helper utility (`cat`, `sleep`, `tail`, `tee`). */
    internal fun isOrphanHelper(pid: Long): Boolean {
        val name = (program(pid) ?: ProcInvokedName(proc).commName(pid))?.lowercase() ?: return false
        return name in ORPHAN_HELPER_PROGRAMS
    }

    /** The executable's name. Claude Code's native installer runs `.../claude/versions/<version>`, whose own name is a
     *  version number, so that layout reads as `claude`; an update that replaced it leaves ` (deleted)` on the link.
     *  Multi-call symlinks in [MULTICALL_BINARIES] (e.g. `seatd-pipe -> seatd`) resolve `/proc/<pid>/exe` to the
     *  target binary, so their verified target is disambiguated via `argv[0]` (falling back to `comm`). */
    private fun program(pid: Long): String? {
        val exe = executablePath(pid) ?: return null
        val versions = exe.parent
        val exeName = exe.fileName?.toString()?.removeSuffix(" (deleted)")
        val aliases = exeName?.let(MULTICALL_BINARIES::get)
        return when {
            versions?.fileName?.toString() == "versions" && versions.parent?.fileName?.toString() == "claude" ->
                "claude"
            exeName != null && VERSIONED_PIPE.matches(exeName) -> "seatd-pipe"
            aliases != null ->
                ProcInvokedName(proc).read(pid)?.takeIf { it in aliases } ?: exeName
            else -> exeName
        }
    }

    private fun executablePath(pid: Long): Path? = if (Files.isDirectory(proc)) {
        try {
            Files.readSymbolicLink(proc.resolve(pid.toString()).resolve("exe"))
        } catch (failure: IOException) {
            HandledFailures.record("peer_owner_processes.read_exe", failure, LogSink {})
            null
        } catch (failure: SecurityException) {
            HandledFailures.record("peer_owner_processes.read_exe_security", failure, LogSink {})
            null
        }
    } else {
        ProcessHandle.of(pid).flatMap { it.info().command() }.map(Path::of).orElse(null)
    }

    private fun capture(process: ProcessHandle): NativeProcess? {
        val start = identity.procStart(process.pid())
        val domain = identity.hostDomain()
        if (start == null || domain == null) return null
        if (!process.isAlive) return null
        return NativeProcess(process.pid(), start, domain)
    }
}

private class ProcInvokedName(private val proc: Path) {
    fun read(pid: Long): String? = if (Files.isDirectory(proc)) {
        cmdlineArg0(pid) ?: commName(pid)
    } else {
        ProcessHandle.of(pid).flatMap { it.info().commandLine() }.orElse(null)
            ?.trim()
            ?.substringBefore(' ')
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.takeIf(String::isNotEmpty)
    }

    /** What [pid] was started with, after its own name. */
    fun arguments(pid: Long): List<String> = if (Files.isDirectory(proc)) {
        cmdline(pid).drop(1)
    } else {
        ProcessHandle.of(pid).flatMap { it.info().arguments() }.map { it.toList() }.orElse(emptyList())
    }

    private fun cmdlineArg0(pid: Long): String? = cmdline(pid).firstOrNull()
        ?.trim()
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.takeIf(String::isNotEmpty)

    private fun cmdline(pid: Long): List<String> {
        val file = proc.resolve(pid.toString()).resolve("cmdline")
        if (!Files.isRegularFile(file)) return emptyList()
        return try {
            Files.readAllBytes(file).decodeToString().split('\u0000')
        } catch (failure: IOException) {
            HandledFailures.record("peer_owner_processes.read_cmdline", failure, LogSink {})
            emptyList()
        }
    }

    fun commName(pid: Long): String? {
        val comm = proc.resolve(pid.toString()).resolve("comm")
        if (!Files.isRegularFile(comm)) return null
        return try {
            Files.readString(comm).trim().takeIf(String::isNotEmpty)
        } catch (failure: IOException) {
            HandledFailures.record("peer_owner_processes.read_comm", failure, LogSink {})
            null
        }
    }
}
