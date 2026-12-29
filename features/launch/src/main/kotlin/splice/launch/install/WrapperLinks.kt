// NEW: Oct 13, 2026 — split from HeadRemoval.kt along its seam: removing a command's wrapper link from the install's
// bin dir is a file-system concern of its own, which the removal asks for once it knows no other head shares the
// command.
package splice.launch.install

import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.storage.config.InstallPaths
import splice.storage.config.LauncherLinks
import java.nio.file.Path

/** Where the wrapper links live; null reads the install's own bin dir. */
public fun interface WrapperBinSource {
    public operator fun invoke(): Path?
}

/** A command's wrapper link in the bin dir, removed only when it is splice's own link there. `claude` never is: it is
 *  Claude Code's own link, which only the wrap and its undo move, and a wrapped `claude` whose head is gone runs Claude
 *  Code directly (the launch shim's direct path). */
public class WrapperLinks(
    private val wrapperBin: WrapperBinSource,
    private val log: LogSink,
    preIsolate: UninstallPreIsolate = NoOpUninstallPreIsolate,
) {
    private val removal = OwnedLinkRemoval(preIsolate)
    private val shim: Path get() = InstallPaths().shareDir.resolve("splice-launch")

    /** A link that is not splice's own, or that will not go, stays; the second is said in the log. */
    public fun unlink(command: String) {
        val bin = wrapperBin() ?: InstallPaths().binDir
        val link = bin.resolve(command)
        if (!isOwnLink(bin, link, command)) return
        val at = link.toString()
        Cancellables.runCatchingCancellable { removal.remove(command, link, shim) }.fold(
            onSuccess = { removed ->
                if (removed is LinkRemoved.Stranded) {
                    log("[models] ${LogSafe.str(command)} at ${LogSafe.str(at)} changed while its link was removed")
                    log("[models] what was there is kept at ${LogSafe.str(removed.at.toString())}")
                }
            },
            onFailure = {
                log("[models] the ${LogSafe.str(command)} link at ${LogSafe.str(at)} could not be removed; it stays")
            },
        )
    }

    /** [command]'s link in the bin dir when it is splice's own there, which retiring a head moves into its backup and
     *  `splice claude check` names; null when there is none, or what is there is not splice's. */
    public fun own(command: String): Path? {
        val bin = wrapperBin() ?: InstallPaths().binDir
        return bin.resolve(command).takeIf { isOwnLink(bin, it, command) }
    }

    private fun isOwnLink(bin: Path, link: Path, command: String): Boolean =
        command.isNotEmpty() && command != CLAUDE_COMMAND && link.normalize().parent == bin.normalize() &&
            LauncherLinks().owns(link, shim)
}
