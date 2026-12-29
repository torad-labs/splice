// NEW: `splice uninstall` — wrapper-symlink removal and the target-resolution
// rule (every head + `splice` for --all, else the one named head). Split from
// InstallCommand.kt (concentration HIGH, 2026-08-19).
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.config.LauncherLinks
import splice.topology.TopologyLoader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink

internal class UninstallCommand(
    private val output: TerminalOutput,
    private val errors: TerminalOutput,
    private val layout: InstallLayout = InstallLayout(),
    private val heads: InstallHeads = InstallHeads(output),
    preIsolate: UninstallPreIsolate = NoOpUninstallPreIsolate,
) {
    private val launcherLinks = LauncherLinks()
    private val removal = OwnedLinkRemoval(preIsolate)

    internal fun uninstall(headArg: String?, env: EnvReader, keepClaude: Boolean = false): Boolean {
        val commands = if (headArg == null || headArg == "--all") {
            val owned = ownedCommands(layout.localBin(env), layout.launchShimPath(env)) ?: return false
            ClaudeOffSplice(env, output).restore(keepClaude)
            owned
        } else {
            uninstallTargets(headArg, env)?.minus(CLAUDE_COMMAND) ?: return false
        }
        return unlink(commands, env)
    }

    /** Removes the link of each of [commands] that is splice's own; false when one could not be. */
    internal fun unlink(commands: Collection<String>, env: EnvReader): Boolean {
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
                !launcherLinks.owns(link, launchShim) -> reportForeign(command, link)
                else -> report(command, link, removal.remove(command, link, launchShim))
            }
        }
        outcome.onFailure { e -> output.line("splice: failed to remove $command: ${SafeFailureText.render(e)}") }
        return outcome.isSuccess
    }

    private fun report(command: String, link: Path, removed: LinkRemoved) = when (removed) {
        LinkRemoved.Removed -> output.line("splice: removed '$command'")
        LinkRemoved.Gone -> Unit
        LinkRemoved.Foreign -> reportForeign(command, link)
        is LinkRemoved.Stranded ->
            output.line("splice: warning: '$command' changed during uninstall; preserved at ${removed.at}")
    }

    private fun reportForeign(command: String, link: Path) {
        val target = Cancellables.runCatchingBestEffort { Files.readSymbolicLink(link) }
            .onFailure { HandledFailures.record("uninstall_command.read_foreign_symlink", it) }
            .getOrNull()
        val pointing = target?.let { " -> $it" }.orEmpty()
        output.line("splice: left foreign '$command' alone ($link$pointing)")
    }

    private fun uninstallTargets(headArg: String, env: EnvReader): List<String>? {
        val configPath = TopologyLoader.configPath(env)
        val attempt = Cancellables.runCatchingCancellable {
            TopologyLoader.read(configPath)
        }
        val topology = attempt.getOrElse { failure ->
            HandledFailures.record("uninstall_command.read_topology", failure)
            return listOf(headArg)
        }
        val off = topology.offHeads.firstOrNull { headArg in it.names }
        return when {
            // A remote `claude`'s link is Claude Code's own, which no remote command removes (Topology.remoteLinks).
            headArg in topology.remote -> listOf(headArg).filter { it in topology.remoteLinks }
            // A door command is linked by its own name (InstallLinker.selected).
            headArg in topology.door.commands -> listOf(headArg)
            topology.resolveHeadKeys(headArg).isEmpty() && off != null -> off.names.toList()
            else -> heads.resolveSpecificHead(topology, headArg)?.let { key ->
                listOf(topology.heads.getValue(key).claude.command ?: key)
            }
        }
    }

    private fun ownedCommands(bin: Path, shim: Path): List<String>? = try {
        if (Files.notExists(bin)) {
            emptyList()
        } else {
            Files.list(bin).use { entries ->
                entries.filter { it.fileName.toString() != CLAUDE_COMMAND && launcherLinks.owns(it, shim) }
                    .map { it.fileName.toString() }.toList()
            }
        }
    } catch (failure: IOException) {
        errors.line("splice uninstall: cannot list $bin: ${SafeFailureText.render(failure)}")
        null
    }
}
