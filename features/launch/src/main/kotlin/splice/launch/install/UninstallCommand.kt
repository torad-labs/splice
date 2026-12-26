// NEW: `splice uninstall` — wrapper-symlink removal and the target-resolution
// rule (every head + `splice` for --all, else the one named head). Split from
// InstallCommand.kt (concentration HIGH, 2026-08-19).
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.path.isSymbolicLink

// why: what uninstall says when asked to remove `claude`, which is Claude Code's own command, never a splice link.
private const val CLAUDE_LEFT =
    "splice: left 'claude' alone: it is Claude Code's own command; " +
        "undo the wrap with POST /api/claude-head/unwrap on the control plane"

/** Test seam invoked immediately before atomic isolation of an owned wrapper symlink during uninstall. */
internal fun interface UninstallPreIsolate {
    operator fun invoke(command: String, link: Path)
}

internal object NoOpUninstallPreIsolate : UninstallPreIsolate {
    override fun invoke(command: String, link: Path) = Unit
}

internal class UninstallCommand(
    private val output: TerminalOutput,
    private val errors: TerminalOutput,
    private val layout: InstallLayout = InstallLayout(),
    private val heads: InstallHeads = InstallHeads(output),
    private val preIsolate: UninstallPreIsolate = NoOpUninstallPreIsolate,
) {
    private val sideBySide = SideBySideCliLink(layout)

    internal fun uninstall(headArg: String?, env: EnvReader): Boolean {
        val targets = uninstallTargets(headArg, env) ?: return false
        if (CLAUDE_COMMAND in targets) output.line(CLAUDE_LEFT)
        val commands = targets - CLAUDE_COMMAND
        val bin = layout.localBin(env)
        val launchShim = layout.launchShimPath(env)
        var ok = true
        for (command in commands) {
            // DR-169: refuse before touching anything. This loop DELETES, and its specific-arg
            // path hands through the operator-typed string verbatim when the topology is unreadable
            // (DR-101, deliberately — the operator named the link). Without a containment law that
            // made `splice uninstall ../something` a symlink deletion outside bin.
            val link = layout.wrapperLinkOrNull(bin, command)
            if (link == null) {
                ok = false
                output.line("splice: refusing '$command': a wrapper must be a bare name directly under $bin")
                continue
            }
            if (!removeCommandLink(command, link, launchShim)) ok = false
        }
        return ok
    }

    private fun removeCommandLink(command: String, link: Path, launchShim: Path): Boolean {
        val outcome = Cancellables.runCatchingCancellable {
            when {
                !link.isSymbolicLink() -> Unit
                !sideBySide.isOwnedBySplice(link, launchShim) -> reportForeign(command, link)
                else -> isolateAndDelete(command, link, launchShim)
            }
        }
        outcome.onFailure { e -> output.line("splice: failed to remove $command: ${SafeFailureText.render(e)}") }
        return outcome.isSuccess
    }

    private fun reportForeign(command: String, link: Path) {
        val target = Cancellables.runCatchingBestEffort { Files.readSymbolicLink(link) }
            .onFailure { HandledFailures.record("uninstall_command.read_foreign_symlink", it) }
            .getOrNull()
        val pointing = target?.let { " -> $it" }.orEmpty()
        output.line("splice: left foreign '$command' alone ($link$pointing)")
    }

    /** Atomically moves [link] to a unique sibling in the same directory before verifying ownership again and
     *  deleting, so a concurrent external replacement between precheck and delete can never be unlinked. */
    private fun isolateAndDelete(command: String, link: Path, launchShim: Path) {
        preIsolate(command, link)
        val staged = link.parent.resolve(".splice-uninstall-$command-${UUID.randomUUID()}")
        try {
            Files.move(link, staged, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: java.nio.file.NoSuchFileException) {
            HandledFailures.record("uninstall_command.vanished", e)
            return
        }
        if (sideBySide.isOwnedBySplice(staged, launchShim)) {
            Files.delete(staged)
            output.line("splice: removed '$command'")
        } else {
            restoreIsolated(staged, link, command)
        }
    }

    /** Restores an isolated non-Splice entry using kernel-atomic no-replace creation (`symlink(2)` / `link(2)`),
     *  never calling ordinary `Files.move` which could overwrite a new occupant; preserves [staged] on failure. */
    private fun restoreIsolated(staged: Path, link: Path, command: String) {
        val restored = Cancellables.runCatchingBestEffort {
            when {
                staged.isSymbolicLink() -> {
                    Files.createSymbolicLink(link, Files.readSymbolicLink(staged))
                    true
                }
                Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS) -> {
                    Files.createLink(link, staged)
                    true
                }
                else -> false
            }
        }.onFailure { HandledFailures.record("uninstall_command.restore_foreign", it) }.getOrDefault(false)
        if (restored) {
            Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
                .onFailure { HandledFailures.record("uninstall_command.cleanup_restored", it) }
            reportForeign(command, link)
        } else {
            output.line("splice: warning: '$command' changed during uninstall; preserved at $staged")
        }
    }

    // Which wrapper commands a `splice uninstall [head]` removes: every head command (+ `splice`
    // itself) for --all, else the one head named by topology key OR wrapper command. Returns null (and
    // prints) for an unknown or ambiguous specific arg, so uninstall fails loudly instead of exiting 0
    // with no output; a specific arg against an unreadable topology falls back to the literal name
    // typed (the operator named the link; the topology only disambiguates).
    private fun uninstallTargets(headArg: String?, env: EnvReader): List<String>? {
        val configPath = TopologyLoader.configPath(env)
        val attempt = Cancellables.runCatchingCancellable {
            TopologyLoader.read(configPath)
        }
        // The failure is NOT dropped here: [attempt] itself is handed to allTargets below, which
        // refuses --all on an unreadable topology rather than silently shrinking it (DR-101).
        if (headArg == null || headArg == "--all") return allTargets(attempt, configPath)
        val topology = attempt.getOrElse { failure ->
            HandledFailures.record("uninstall_command.read_topology", failure)
            return listOf(headArg)
        }
        val off = topology.offHeads.firstOrNull { headArg in it.names }
        return when {
            // A remote `claude`'s link is Claude Code's own, which no remote command removes (Topology.remoteLinks).
            headArg in topology.remote -> listOf(headArg).filter { it in topology.remoteLinks }
            topology.resolveHeadKeys(headArg).isEmpty() && off != null -> off.names.toList()
            else -> heads.resolveSpecificHead(topology, headArg)?.let { key ->
                listOf(topology.heads.getValue(key).claude.command ?: key)
            }
        }
    }

    /** The commands of what is off, which splice.toml still declares: a head's, a door command and a remote one, but
     *  never a remote `claude`, whose link is Claude Code's own. */
    private fun offCommands(topology: Topology): List<String> =
        topology.offHeads.flatMap { it.names } + (topology.off.flatMap { it.names } - CLAUDE_COMMAND)

    /** DR-101: --all with no readable topology must never silently shrink to the self-link (the
     *  old fallback was the literal "--all", so head wrappers stayed installed while the command
     *  exited 0 saying nothing). Genuine absence (NoSuchFileException — the positive evidence of
     *  absence) is a fresh box: self-link only, but SAID. Anything else is an unreadable/corrupt
     *  config: refuse loudly with nothing removed, so the retry after the fix removes everything. */
    private fun allTargets(
        attempt: Result<Topology>,
        configPath: java.nio.file.Path,
    ): List<String>? {
        val topology = attempt.getOrNull()
        if (topology != null) {
            val commands = topology.heads.map { (k, h) -> h.claude.command ?: k } + topology.remoteLinks +
                topology.door.commands.keys + offCommands(topology)
            return (commands + SELF_COMMAND + CLAUDE_SPLICE_COMMAND).distinct()
        }
        if (attempt.exceptionOrNull() is java.nio.file.NoSuchFileException) {
            output.line(
                "splice: no config at $configPath, so only the '$SELF_COMMAND' and '$CLAUDE_SPLICE_COMMAND' links " +
                    "are removed",
            )
            return listOf(SELF_COMMAND, CLAUDE_SPLICE_COMMAND)
        }
        val reason = attempt.exceptionOrNull()?.let { splice.core.util.SafeFailureText.render(it) } ?: "unknown"
        errors.line(
            "splice uninstall --all: $configPath unreadable ($reason). " +
                "Old command links NOT removed; fix or delete the config and re-run",
        )
        return null
    }
}
