// Taking one of splice's command links out of the bin folder, for uninstall and for a head's removal alike.
package splice.launch.install

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.config.LauncherLinks
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.path.isSymbolicLink

/** Test seam invoked immediately before atomic isolation of an owned wrapper symlink. */
public fun interface UninstallPreIsolate {
    public operator fun invoke(command: String, link: Path)
}

internal object NoOpUninstallPreIsolate : UninstallPreIsolate {
    override fun invoke(command: String, link: Path) = Unit
}

/** What became of a link that was splice's own when its removal began. */
internal sealed class LinkRemoved {
    data object Removed : LinkRemoved()

    data object Gone : LinkRemoved()

    /** Another program took the name in the meantime, and still has it. */
    data object Foreign : LinkRemoved()

    /** Another program took the name in the meantime and could not be put back; it is at [at]. */
    data class Stranded(val at: Path) : LinkRemoved()
}

internal class OwnedLinkRemoval(private val preIsolate: UninstallPreIsolate) {
    private val launcherLinks = LauncherLinks()

    /** Atomically moves [link] to a unique sibling in the same directory before verifying ownership again and
     *  deleting, so a concurrent external replacement between precheck and delete can never be unlinked. */
    fun remove(command: String, link: Path, launchShim: Path): LinkRemoved {
        preIsolate(command, link)
        val staged = link.parent.resolve(".splice-uninstall-$command-${UUID.randomUUID()}")
        try {
            Files.move(link, staged, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: NoSuchFileException) {
            HandledFailures.record("uninstall_command.vanished", e)
            return LinkRemoved.Gone
        }
        if (!launcherLinks.owns(staged, launchShim)) return restore(staged, link)
        Files.delete(staged)
        return LinkRemoved.Removed
    }

    /** Restores an isolated non-Splice entry using kernel-atomic no-replace creation (`symlink(2)` / `link(2)`),
     *  never calling ordinary `Files.move` which could overwrite a new occupant; preserves [staged] on failure. */
    private fun restore(staged: Path, link: Path): LinkRemoved {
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
        if (!restored) return LinkRemoved.Stranded(staged)
        Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
            .onFailure { HandledFailures.record("uninstall_command.cleanup_restored", it) }
        return LinkRemoved.Foreign
    }
}
