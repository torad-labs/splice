// NEW: default side-by-side `claude-splice` CLI symlink linker and exact-target ownership check. Installed beside
// `splice` by `install.sh`, `splice install --all`, `splice setup`, and `splice upgrade --aftercare` without touching
// default `claude` or user Claude Code files, and never overwriting or deleting a foreign file or symlink.
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink

/** Outcome of ensuring the default side-by-side `claude-splice` CLI symlink beside `splice`. */
public sealed class SideBySideCliResult {
    /** Created `~/.local/bin/claude-splice -> splice-launch`. */
    public data class Linked(public val link: Path) : SideBySideCliResult()

    /** Already linked directly to the current `splice-launch`. */
    public data object Current : SideBySideCliResult()

    /** A user-owned file or foreign symlink already sits at `claude-splice` and was left untouched. */
    public data class SkippedForeign(public val reason: String) : SideBySideCliResult()

    /** Could not claim the symlink (for example permissions or a concurrent foreign creator). */
    public data class Failed(public val reason: String) : SideBySideCliResult()
}

/** Inputs for deciding whether `splice install` should ensure the default side-by-side `claude-splice` link. */
internal data class SideBySideInstallRequest(
    val headArg: String?,
    val requested: List<Pair<String, String>>,
    val selected: List<Pair<String, String>>,
    val retired: Boolean,
)

/** Non-clobbering linker and exact-target ownership check for Splice-managed CLI wrapper symlinks. */
internal class SideBySideCliLink(
    private val layout: InstallLayout = InstallLayout(),
    private val claim: WrapperClaim = ExclusiveSymlinkClaim,
) {
    /** TRUE only when [link] is a symlink whose stored target literally equals this installation's [launchShim], or is
     *  a relative symlink resolving to the exact same file on disk. Dangling or ambiguous targets return false. */
    internal fun isOwnedBySplice(link: Path, launchShim: Path): Boolean {
        if (!link.isSymbolicLink()) return false
        val target = Cancellables.runCatchingBestEffort { Files.readSymbolicLink(link) }
            .onFailure { HandledFailures.record("side_by_side_cli_link.read_symlink", it) }
            .getOrNull() ?: return false
        val normalizedShim = launchShim.toAbsolutePath().normalize()
        return when {
            target == launchShim || target == normalizedShim -> true
            !target.isAbsolute -> Cancellables.runCatchingBestEffort { Files.isSameFile(link, launchShim) }
                .onFailure { HandledFailures.record("side_by_side_cli_link.is_same_file", it) }
                .getOrDefault(false)
            else -> false
        }
    }

    /** Ensures `claude-splice` points to the installed `splice-launch` for [env], creating the bin dir if needed. */
    internal fun ensureFor(env: EnvReader, output: TerminalOutput): SideBySideCliResult {
        val launchShim = layout.launchShimPath(env)
        val shimFailure = Cancellables.runCatchingCancellable { Files.getLastModifiedTime(launchShim) }
            .exceptionOrNull()
        if (shimFailure != null) {
            return SideBySideCliResult.Failed(
                "launch shim at $launchShim is unavailable (${SafeFailureText.render(shimFailure)})",
            )
        }
        val bin = layout.localBin(env)
        return try {
            Files.createDirectories(bin)
            ensure(bin, launchShim, output)
        } catch (failure: IOException) {
            failed("could not prepare $bin (${SafeFailureText.render(failure)})", output)
        }
    }

    /** Ensures `[bin]/claude-splice -> [launchShim]` after a whole install (or explicit unretired legacy mapping),
     *  skipping when explicitly retired or already claimed by a foreign file/symlink. */
    internal fun ensureAfterInstall(request: SideBySideInstallRequest, env: EnvReader, output: TerminalOutput) {
        val explicit = request.selected.any { (_, command) -> command == CLAUDE_SPLICE_COMMAND }
        val whole = request.headArg == null || request.headArg == "--all"
        val inTopology = request.requested.any { (_, command) -> command == CLAUDE_SPLICE_COMMAND }
        val eligible = explicit || (whole && !inTopology && !request.retired)
        if (eligible) ensure(layout.localBin(env), layout.launchShimPath(env), output)
    }

    /** Ensures `[bin]/claude-splice -> [launchShim]` using pure exclusive symlink creation; existing unproven links
     *  (including symlinks to another checkout's `splice-launch`) are skipped untouched rather than unlinked. */
    internal fun ensure(bin: Path, launchShim: Path, output: TerminalOutput): SideBySideCliResult {
        val link = layout.wrapperLinkOrNull(bin, CLAUDE_SPLICE_COMMAND)
            ?: return SideBySideCliResult.Failed("invalid wrapper path under $bin")
        val exists = Files.exists(link, NOFOLLOW_LINKS)
        return when {
            !exists -> claimExclusive(link, launchShim, output)
            !link.isSymbolicLink() -> foreign("$link is not a symlink", output)
            isOwnedBySplice(link, launchShim) -> SideBySideCliResult.Current
            else -> foreignLink(link, output)
        }
    }

    private fun foreignLink(link: Path, output: TerminalOutput): SideBySideCliResult {
        val target = Cancellables.runCatchingCancellable { Files.readSymbolicLink(link) }.getOrElse { failure ->
            return failed("$link could not be read (${SafeFailureText.render(failure)})", output)
        }
        return foreign("$link -> $target", output)
    }

    private fun claimExclusive(link: Path, launchShim: Path, output: TerminalOutput): SideBySideCliResult = try {
        claim(link, launchShim)
        output.line("splice: installed '$CLAUDE_SPLICE_COMMAND' -> $launchShim")
        SideBySideCliResult.Linked(link)
    } catch (failure: IOException) {
        failed("$link was not claimable (${SafeFailureText.render(failure)})", output)
    }

    private fun foreign(reason: String, output: TerminalOutput): SideBySideCliResult {
        output.line(
            "splice: warning: left foreign '$CLAUDE_SPLICE_COMMAND' alone ($reason); " +
                "run 'splice launch claude' instead",
        )
        return SideBySideCliResult.SkippedForeign(reason)
    }

    private fun failed(reason: String, output: TerminalOutput): SideBySideCliResult {
        output.line(
            "splice: warning: could not link '$CLAUDE_SPLICE_COMMAND' ($reason); " +
                "run 'splice launch claude' instead",
        )
        return SideBySideCliResult.Failed(reason)
    }
}
