// NEW: the install/link half of `splice install` — wrapper-symlink creation and
// the whole-topology command-collision check. Split from InstallCommand.kt
// (concentration HIGH, 2026-08-19). Path wrappers stay named methods on
// InstallLayout; they are not inlined into install().
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.storage.config.LauncherLinks
import splice.terminal.ConfirmPrompt
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal const val SELF_COMMAND = "splice"

// why: what install and add say when they name the head plain `claude` runs while `claude` is not wrapped yet.
internal const val CLAUDE_UNWRAPPED =
    "plain `claude` is not wrapped, so it runs Claude Code directly and not through splice; " +
        "run `splice claude door` or turn it on under Providers in the console"

/** The one wrapper name-claiming primitive. A seam (SymlinkOp precedent): the DR-67 safety
 *  property — a foreign file that appears AFTER the precheck wins, never gets eaten — is only
 *  testable on the production path if a test can interleave that creator before the claim. */
internal fun interface WrapperClaim {
    operator fun invoke(link: Path, target: Path)
}

/** The production claim: symlink(2) is exclusive, so it can NEVER replace an existing entry —
 *  the old staged ATOMIC_MOVE + REPLACE_EXISTING replaced whatever sat at the name by move
 *  time, eating a concurrently created foreign file the precheck never saw. */
internal object ExclusiveSymlinkClaim : WrapperClaim {
    override fun invoke(link: Path, target: Path) {
        Files.createSymbolicLink(link, target)
    }
}

internal class InstallLinker(
    private val output: TerminalOutput,
    private val layout: InstallLayout = InstallLayout(),
    private val heads: InstallHeads = InstallHeads(output),
    private val claim: WrapperClaim = ExclusiveSymlinkClaim,
) {
    private val retired = InstallRetired(output)
    private val links = CommandLinks(output, claim)

    internal fun missingShim(env: EnvReader): String? = shimRefusal(layout.launchShimPath(env))

    internal fun install(headArg: String?, env: EnvReader, replace: Set<String> = emptySet()): InstallResult {
        val shim = layout.launchShimPath(env)
        shimRefusal(shim)?.let { return InstallResult.Refused(it) }
        val topology = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath(env))
        val requested = selected(topology, headArg) ?: return InstallResult.Declined
        unwrappedClaude(topology, headArg, env)?.let { return InstallResult.Refused(it) }
        val targets = targets(requested, headArg, topology, env)
        warnIfOffPath(env)
        val installed = results(targets.map { command -> link(command, env, command in replace) })
        installed.left.forEach { output.line("splice: left '${it.command}' alone: ${it.reason}") }
        return installed
    }

    private fun targets(
        requested: List<Pair<String, String>>,
        headArg: String?,
        topology: Topology,
        env: EnvReader,
    ): Set<String> {
        val kept = retired.kept(requested, topology, env)
        val owners = kept.groupBy({ it.second }, { it.first })
        owners.filterValues { it.size > 1 }.forEach { (name, keys) ->
            output.line("splice: '$name' names several heads: ${keys.joinToString()}; change one in splice.toml")
        }
        val names = owners.keys + SELF_COMMAND
        val whole = headArg == null || headArg == "--all"
        val implicit = whole && requested.none { it.second == CLAUDE_SPLICE_COMMAND }
        val extra = implicit && !retired.isCommandRetired(CLAUDE_SPLICE_COMMAND, env, topology)
        return if (extra) names + CLAUDE_SPLICE_COMMAND else names
    }

    private fun warnIfOffPath(env: EnvReader) {
        val bin = layout.localBin(env)
        if (bin.toString() !in env("PATH").orEmpty().split(':')) {
            output.line("splice: add $bin to your PATH to use the wrappers")
        }
    }

    internal fun link(command: String, env: EnvReader, replace: Boolean = false): CommandLink {
        val bin = layout.localBin(env)
        val link = layout.wrapperLinkOrNull(bin, command)
            ?: return CommandLink.Failed("skipped '$command': a command must be a bare name directly under $bin")
        return links.link(link, layout.launchShimPath(env), replace)
    }

    private fun results(all: List<CommandLink>): InstallResult.Linked {
        val failures = all.filterIsInstance<CommandLink.Failed>().map { it.reason }
        failures.forEach { output.line("splice: $it") }
        return InstallResult.Linked(all.filterIsInstance<CommandLink.Taken>(), failures)
    }

    internal fun settle(result: InstallResult.Linked, env: EnvReader, ask: ConfirmPrompt): Boolean {
        val shim = layout.launchShimPath(env)
        val choices = result.left.map {
            val question = "${it.reason}. Replace it and keep the old one as ${it.backup}?"
            if (ask(question, false)) links.replace(it, shim) else it
        }
        val settled = results(choices)
        val command = if (runsShim(SELF_COMMAND, env)) SELF_COMMAND else "SPLICE_HEAD=splice '$shim'"
        settled.left.forEach {
            output.line("splice: ${it.reason}. To replace it and keep a copy: $command install --replace ${it.command}")
        }
        return settled.left.isEmpty() && (settled.failed + result.failed).isEmpty()
    }

    internal fun runsShim(command: String, env: EnvReader): Boolean {
        val link = layout.wrapperLinkOrNull(layout.localBin(env), command) ?: return false
        return LauncherLinks().owns(link, layout.launchShimPath(env))
    }

    private fun unwrappedClaude(topology: Topology, headArg: String?, env: EnvReader): String? {
        val head = headArg?.let(topology.heads::get) ?: return null
        val isClaude = (head.claude.command ?: headArg) == CLAUDE_COMMAND
        return CLAUDE_UNWRAPPED.takeIf { isClaude && !runsShim(CLAUDE_COMMAND, env) }
    }

    /** Every command for --all/no-arg, else the one named: a remote command (LAN share) by its name, a head by
     *  topology key OR wrapper command. Null when [headArg] names nothing, which has already printed why (unknown vs
     *  ambiguous). */
    private fun selected(topology: Topology, headArg: String?): List<Pair<String, String>>? = when {
        headArg == null || headArg == "--all" -> commands(topology)
        // A remote `claude` is reached through the wrapped `claude`, so it has no link to make (Topology.remoteLinks).
        headArg in topology.remote -> listOf(headArg to headArg).filter { it.first in topology.remoteLinks }
        // custom-provider (cp-command): a door command is linked by its own name, like a remote command
        headArg in topology.door.commands -> listOf(headArg to headArg)
        else -> heads.resolveSpecificHead(topology, headArg)
            ?.let { key -> commands(topology).filter { it.first == key } }
    }

    /** Each command the topology links, with what runs it: a head's wrapper command (or its key) with the head's
     *  key, and a remote command (LAN share, `[remote.<command>]`) with its own name, `claude` aside. */
    private fun commands(topology: Topology): List<Pair<String, String>> =
        topology.heads.map { (key, head) -> key to (head.claude.command ?: key) }
            // `claude` is Claude Code's own link: only the wrap points it at the shim, recording the real binary
            // first. A head keyed `claude` with no command of its own is reached through that wrap, never linked here.
            .filterNot { (_, command) -> command == CLAUDE_COMMAND } +
            topology.remoteLinks.map { it to it } + topology.door.commands.keys.map { it to it }

    private fun shimRefusal(launchShim: Path): String? {
        val failure = Cancellables.runCatchingCancellable { Files.getLastModifiedTime(launchShim) }
            .exceptionOrNull() ?: return unrunnable(launchShim)
        val noSuch = failure is java.nio.file.NoSuchFileException
        val entryPresent = Files.exists(launchShim, NOFOLLOW_LINKS)
        return when {
            noSuch && !entryPresent -> "launch shim not found at $launchShim (run install.sh)"
            noSuch -> "launch shim at $launchShim is a dangling symlink: its target is gone; run install.sh"
            else ->
                "launch shim at $launchShim is unreadable (${SafeFailureText.render(failure)}); " +
                    "fix access to it and its parents, not reinstall"
        }
    }

    /** A folder, or a file nobody may run, at the shim's path would leave every command linked to it dead. */
    private fun unrunnable(launchShim: Path): String? =
        "launch shim at $launchShim is not a program that can run; install.sh lays it afresh"
            .takeUnless { Files.isRegularFile(launchShim) && Files.isExecutable(launchShim) }
}

/** What an install did. A refusal is a sentence splice composed from paths, command names and head keys, so the CLI
 *  boundary prints it verbatim instead of a JVM trace (the V4-212 real run: setup without the launch shim). */
public sealed class InstallResult {
    /** The wrappers are linked, less those [left] to another program and those that [failed], each with its reason. */
    public data class Linked(val left: List<CommandLink.Taken>, val failed: List<String>) : InstallResult()

    /** Nothing was installed and the reason is already printed (an unknown or ambiguous head). */
    public data object Declined : InstallResult()

    /** The install cannot honour the topology or the filesystem; [sentence] says why. */
    public class Refused(public val sentence: String) : InstallResult()
}
