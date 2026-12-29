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
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.path.isSymbolicLink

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
    private val launcherLinks = LauncherLinks()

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
        if (launcherLinks.owns(staged, launchShim)) {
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
