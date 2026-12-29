// NEW: all the names splice installs use the same exclusive claim and backup rules.
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.config.LauncherLinks
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

public sealed class CommandLink {
    public data class Linked(val link: Path) : CommandLink()
    public data object Current : CommandLink()
    public data class Failed(val reason: String) : CommandLink()
    public data class Taken(
        val link: Path,
        val reason: String,
        internal val key: String?,
        internal val backup: Path,
    ) : CommandLink() {
        public val command: String get() = link.fileName.toString()
    }
}

internal class CommandLinks(
    private val output: TerminalOutput,
    private val claim: WrapperClaim = ExclusiveSymlinkClaim,
) {
    fun link(link: Path, shim: Path, replace: Boolean = false): CommandLink = try {
        Files.createDirectories(link.parent)
        when {
            LauncherLinks().owns(link, shim) -> CommandLink.Current
            Files.notExists(link, NOFOLLOW_LINKS) -> create(link, shim)
            else -> existing(link, shim, replace)
        }
    } catch (failure: IOException) {
        CommandLink.Failed("$link was not claimable (${SafeFailureText.render(failure)})")
    }

    private fun existing(link: Path, shim: Path, replace: Boolean): CommandLink {
        val symbolic = Files.isSymbolicLink(link)
        if (!Files.isRegularFile(link) && !symbolic) return CommandLink.Failed("$link is not a file or link")
        val target = if (symbolic) Files.readSymbolicLink(link) else link
        val saved = link.resolveSibling("${link.fileName}.before-splice-${System.currentTimeMillis()}")
        val taken = CommandLink.Taken(link, "$link runs $target, not splice", key(link), saved)
        val dangling = symbolic && Files.notExists(link)
        return if (replace || dangling) replace(taken, shim) else taken
    }

    private fun key(file: Path): String? = Files.getAttribute(file, "basic:fileKey", NOFOLLOW_LINKS)?.toString()

    fun replace(taken: CommandLink.Taken, shim: Path): CommandLink = try {
        val link = taken.link
        if (key(link) != taken.key) {
            CommandLink.Failed("$link changed; run splice install again to review the new command")
        } else {
            Files.move(link, taken.backup)
            claimVacated(taken, shim)
        }
    } catch (failure: IOException) {
        CommandLink.Failed("could not replace ${taken.link}: ${SafeFailureText.render(failure)}")
    }

    private fun claimVacated(taken: CommandLink.Taken, shim: Path): CommandLink = try {
        create(taken.link, shim).also {
            output.line("splice: kept ${taken.link} as ${taken.backup}. To undo: mv '${taken.backup}' '${taken.link}'")
        }
    } catch (failure: IOException) {
        CommandLink.Failed("could not replace ${taken.link}: ${SafeFailureText.render(failure)}; ${putBack(taken)}")
    }

    /** The command goes back under its name, unless another program took the name meanwhile. A rename, since what
     *  stopped the new link can be a disk with no room for another entry. */
    private fun putBack(taken: CommandLink.Taken): String = try {
        Files.move(taken.backup, taken.link)
        "it runs as before"
    } catch (blocked: IOException) {
        HandledFailures.record("command_links.put_back", blocked)
        "it is kept as ${taken.backup}"
    }

    private fun create(link: Path, shim: Path): CommandLink {
        claim(link, shim)
        output.line("splice: installed '${link.fileName}' -> $shim")
        return CommandLink.Linked(link)
    }
}
