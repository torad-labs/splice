// NEW: the install/link half of `splice install` — wrapper-symlink creation and
// the whole-topology command-collision check. Split from InstallCommand.kt
// (concentration HIGH, 2026-08-19). Path wrappers stay named methods on
// InstallLayout; they are not inlined into install().
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink

internal const val SELF_COMMAND = "splice"

// why: what install and add say when they name the head plain `claude` runs while `claude` is not wrapped yet.
internal const val CLAUDE_UNWRAPPED =
    "plain `claude` is not wrapped, so it runs Claude Code directly and not through splice; " +
        "`splice setup` wraps it, or POST /api/claude-head/wrap on the control plane"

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
    private val sideBySide = SideBySideCliLink(layout, claim)

    internal fun install(headArg: String?, env: EnvReader): InstallResult {
        val topology = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath(env))
        val launchShim = layout.launchShimPath(env)
        shimRefusal(launchShim)?.let { return InstallResult.Refused(it) }
        val bin = layout.localBin(env)
        Files.createDirectories(bin)
        val requested = selected(topology, headArg) ?: return InstallResult.Declined
        val selected = retired.kept(requested, topology, env)
        val refusal = unwrappedClaude(topology, headArg, env)
            ?: collisionRefusal(topology)
            ?: linkRefusal(bin, selected, launchShim)
        if (refusal == null) sideBySide.ensureForWholeInstall(headArg, requested, bin, launchShim, output)
        // Said only when it is true: doctor, a few lines later, grades the same fact.
        val onPath = env("PATH").orEmpty().split(':').any { it == bin.toString() }
        if (refusal == null && !onPath) output.line("splice: add $bin to your PATH to use the wrappers")
        return if (refusal == null) InstallResult.Linked else InstallResult.Refused(refusal)
    }

    /** Link `splice` itself into `~/.local/bin/splice` so the CLI stays on PATH. */
    internal fun installSelf(env: EnvReader): InstallResult = installShortcut(SELF_COMMAND, env)

    /** Link a standalone command (such as `splice` or `claude-splice`) directly to the launch shim. */
    internal fun installShortcut(command: String, env: EnvReader): InstallResult {
        val launchShim = layout.launchShimPath(env)
        shimRefusal(launchShim)?.let { return InstallResult.Refused(it) }
        val bin = layout.localBin(env)
        Files.createDirectories(bin)
        val refusal = linkOne(bin, command, launchShim)
        return if (refusal == null) InstallResult.Linked else InstallResult.Refused(refusal)
    }

    /** TRUE when [command]'s link here runs the launch shim, so the command asks splice where to run: a head's
     *  wrapper, or `claude` once `splice setup` wrapped it. No link, or a link to anything else, is false. */
    internal fun runsShim(command: String, env: EnvReader): Boolean {
        val link = layout.wrapperLinkOrNull(layout.localBin(env), command) ?: return false
        return link.isSymbolicLink() && Files.readSymbolicLink(link) == layout.launchShimPath(env)
    }

    /** [CLAUDE_UNWRAPPED] when [headArg] names the head plain `claude` runs while `claude` is not wrapped: that
     *  head has no link of its own to lay, so reporting it linked would send its person to a command that bypasses
     *  splice. */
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

    /** Validate the WHOLE topology's commands (+ `splice`) on EVERY install, not just this
     *  invocation — otherwise sequential single-head installs silently retarget an existing
     *  wrapper symlink onto a command another head already owns. */
    private fun collisionRefusal(topology: Topology): String? {
        val commandOwners = commands(topology)
            .map { (key, command) -> command to key }
            .plus(SELF_COMMAND to SELF_COMMAND)
            .groupBy({ it.first }, { it.second })
        val collisions = commandOwners.filterValues { it.size > 1 }
        if (collisions.isEmpty()) return null
        val owners = collisions.entries.joinToString("; ") { (command, keys) ->
            "$command <- ${keys.joinToString(", ")}"
        }
        return "topology maps multiple heads to one wrapper command: $owners"
    }

    /** The first reason a selected wrapper (or `splice` itself) cannot be linked, all checked before any is linked. */
    private fun linkRefusal(bin: Path, requested: List<Pair<String, String>>, launchShim: Path): String? {
        val commands = requested.map { it.second } + SELF_COMMAND
        return commands.firstNotNullOfOrNull { command -> replaceableRefusal(bin, command) }
            ?: requested.firstNotNullOfOrNull { (_, command) -> linkOne(bin, command, launchShim) }
            ?: linkOne(bin, SELF_COMMAND, launchShim)
    }

    /** DR-169: [InstallLayout.wrapperLinkOrNull]'s refusal as the sentence install already uses for a bad
     *  topology — the same shape as the command-collision check above, and for the same reason: install.sh
     *  must not print success over a topology it could not honour. Null when the name can be linked. */
    private fun replaceableRefusal(bin: Path, command: String): String? {
        val link = layout.wrapperLinkOrNull(bin, command)
            ?: return "wrapper command '$command' must be a bare name directly under $bin"
        return notSymlinkRefusal(link)
    }

    private fun notSymlinkRefusal(link: Path): String? =
        if (Files.exists(link, NOFOLLOW_LINKS) && !link.isSymbolicLink()) "$link exists and is not a symlink" else null

    /** Links one wrapper; the sentence for why it could not be, or null when it is linked. */
    private fun linkOne(bin: Path, command: String, launchShim: Path): String? {
        val link = layout.wrapperLinkOrNull(bin, command)
            ?: return "wrapper command '$command' must be a bare name directly under $bin"
        notSymlinkRefusal(link)?.let { return it }
        return try {
            // DR-67: delete only a CONFIRMED symlink, then claim exclusively — a foreign file that
            // appears between the check and the claim wins, and the install fails loud.
            // DR-84: remember the old target first — the delete used to run OUTSIDE this try, so a
            // failed claim (concurrent install, ENOSPC) left NOTHING at a command name that held a
            // working wrapper. A failed claim now puts the previous target back.
            val previous = if (link.isSymbolicLink()) Files.readSymbolicLink(link) else null
            if (previous != null) Files.deleteIfExists(link)
            claimOrRestore(link, launchShim, previous)
            // `splice` itself is relinked beside every wrapper, so it is announced when its link is made or changed
            // and not each time: a setup that added three commands said "installed 'splice'" five times.
            if (command != SELF_COMMAND || previous != launchShim) {
                output.line("splice: installed '$command' -> $launchShim")
            }
            null
        } catch (e: java.io.IOException) {
            "failed to link $command: $link was not claimable (${SafeFailureText.render(e)})"
        }
    }

    /** DR-84: the claim, undoing the [linkOne] delete on failure. Restore is exclusive too — a
     *  foreign creator that won the window keeps its file (DR-67's law outranks the restore) —
     *  and best-effort, saying so when it also fails (ENOSPC hits both). */
    private fun claimOrRestore(link: Path, launchShim: Path, previous: Path?) {
        try {
            claim(link, launchShim)
        } catch (e: java.io.IOException) {
            val restored = previous == null ||
                Cancellables.runCatchingCancellable { ExclusiveSymlinkClaim(link, previous) }.isSuccess
            if (!restored) output.line("splice: warning: the previous wrapper at $link could not be restored")
            throw e
        }
    }

    /** DR-74: the shim pre-flight follows the absence law — bare exists() read a dangling link,
     *  an untraversable parent, and an inaccessible shim all as "not installed", telling the
     *  operator to reinstall through what is actually a permissions problem. Only proven absence
     *  keeps the install.sh remedy; indeterminate access aborts naming the real one. DR-85: a
     *  DANGLING link (NoSuch through the link, entry present NOFOLLOW) is a third state — it
     *  needs exactly the reinstall the unreadable wording forbids (the MgmtKey idiom). Null when the shim is
     *  there. */
    private fun shimRefusal(launchShim: Path): String? {
        val failure = Cancellables.runCatchingCancellable { Files.getLastModifiedTime(launchShim) }
            .exceptionOrNull() ?: return null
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
}

/** What an install did. A refusal is a sentence splice composed from paths, command names and head keys, so the CLI
 *  boundary prints it verbatim instead of a JVM trace (the V4-212 real-rig run: setup without the launch shim). */
public sealed class InstallResult {
    /** The wrappers are linked. */
    public data object Linked : InstallResult()

    /** Nothing was installed and the reason is already printed (an unknown or ambiguous head). */
    public data object Declined : InstallResult()

    /** The install cannot honour the topology or the filesystem; [sentence] says why. */
    public class Refused(public val sentence: String) : InstallResult()
}
