// NEW: default side-by-side `claude-splice` CLI symlink linker and ownership check. Installed beside `splice` by
// `install.sh`, `splice install --all`, `splice setup`, and `splice upgrade --aftercare` without touching `~/.claude`
// or default `claude`, and never overwriting or deleting a foreign file or symlink at `~/.local/bin/claude-splice`.
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink

/** Outcome of ensuring the default side-by-side `claude-splice` CLI symlink beside `splice`. */
public sealed class SideBySideCliResult {
    /** Created or updated `~/.local/bin/claude-splice -> splice-launch`. */
    public data class Linked(public val link: Path) : SideBySideCliResult()

    /** Already linked directly to the current `splice-launch`. */
    public data object Current : SideBySideCliResult()

    /** A user-owned file or symlink already sits at `claude-splice` and was left untouched. */
    public data class SkippedForeign(public val reason: String) : SideBySideCliResult()

    /** Could not claim the symlink (for example permissions or a concurrent foreign creator). */
    public data class Failed(public val reason: String) : SideBySideCliResult()
}

/** Non-clobbering linker and ownership check for the default side-by-side `claude-splice` CLI command. */
internal class SideBySideCliLink(
    private val layout: InstallLayout = InstallLayout(),
    private val claim: WrapperClaim = ExclusiveSymlinkClaim,
) {
    /** TRUE only when [link] is a symlink pointing to [launchShim] or another `splice-launch` shim. */
    internal fun isOwnedBySplice(link: Path, launchShim: Path): Boolean {
        if (!link.isSymbolicLink()) return false
        val target = Cancellables.runCatchingBestEffort { Files.readSymbolicLink(link) }.getOrNull() ?: return false
        return target == launchShim || target.fileName?.toString() == SHIM_FILENAME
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

    /** Ensures `[bin]/claude-splice -> [launchShim]` for whole installs when no legacy head already claimed it. */
    internal fun ensureForWholeInstall(
        headArg: String?,
        selected: List<Pair<String, String>>,
        bin: Path,
        launchShim: Path,
        output: TerminalOutput,
    ) {
        val wholeInstall = headArg == null || headArg == "--all"
        if (!wholeInstall || selected.any { (_, command) -> command == CLAUDE_SPLICE_COMMAND }) return
        ensure(bin, launchShim, output)
    }

    /** Ensures `[bin]/claude-splice -> [launchShim]` without clobbering any foreign file or foreign symlink. */
    internal fun ensure(bin: Path, launchShim: Path, output: TerminalOutput): SideBySideCliResult {
        val link = layout.wrapperLinkOrNull(bin, CLAUDE_SPLICE_COMMAND)
            ?: return SideBySideCliResult.Failed("invalid wrapper path under $bin")
        val isLink = link.isSymbolicLink()
        val exists = Files.exists(link, NOFOLLOW_LINKS)
        return when {
            exists && !isLink -> foreign("$link is not a symlink", output)
            !isLink -> claimLink(link, launchShim, previous = null, output)
            else -> updateExistingLink(link, launchShim, output)
        }
    }

    private fun updateExistingLink(link: Path, launchShim: Path, output: TerminalOutput): SideBySideCliResult {
        val previous = Cancellables.runCatchingCancellable { Files.readSymbolicLink(link) }.getOrElse { failure ->
            return failed("$link could not be read (${SafeFailureText.render(failure)})", output)
        }
        return when {
            previous == launchShim -> SideBySideCliResult.Current
            previous.fileName?.toString() != SHIM_FILENAME -> foreign("$link -> $previous", output)
            else -> claimLink(link, launchShim, previous, output)
        }
    }

    private fun claimLink(
        link: Path,
        launchShim: Path,
        previous: Path?,
        output: TerminalOutput,
    ): SideBySideCliResult = try {
        if (previous != null) Files.deleteIfExists(link)
        claimOrRestore(link, launchShim, previous, output)
        output.line("splice: installed '$CLAUDE_SPLICE_COMMAND' -> $launchShim")
        SideBySideCliResult.Linked(link)
    } catch (failure: IOException) {
        failed("$link was not claimable (${SafeFailureText.render(failure)})", output)
    }

    private fun claimOrRestore(link: Path, launchShim: Path, previous: Path?, output: TerminalOutput) {
        try {
            claim(link, launchShim)
        } catch (failure: IOException) {
            val restored = previous == null ||
                Cancellables.runCatchingCancellable { ExclusiveSymlinkClaim(link, previous) }.isSuccess
            if (!restored) output.line("splice: warning: the previous wrapper at $link could not be restored")
            throw failure
        }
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

// why: identifies symlinks managed by splice's launcher even across relocated SPLICE_SHARE_DIR paths.
private const val SHIM_FILENAME = "splice-launch"
