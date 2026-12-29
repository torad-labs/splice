// NEW: narrow filesystem port for the materializer's symlink operations.
package splice.client

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

internal class MaterializeFiles(private val symlink: SymlinkOp) {
    internal fun replaceWithSymlink(src: Path, dst: Path) {
        if (Files.isDirectory(dst, NOFOLLOW_LINKS)) {
            return
        }
        val staged = dst.resolveSibling(".${dst.fileName}.splice-link-${UUID.randomUUID()}")
        symlink(staged, src)
        try {
            Files.move(staged, dst, REPLACE_EXISTING, ATOMIC_MOVE)
        } finally {
            HandledFailures.recordResult(
                Cancellables.runCatchingCleanup { Files.deleteIfExists(staged) },
                "claude_config_materializer.staged_link_cleanup",
            )
        }
    }
}
