// NEW: narrow filesystem port for the materializer's symlink and real-path operations.
package splice.client

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlin.io.path.isSymbolicLink

internal class MaterializeFiles(private val symlink: SymlinkOp) {
    /** Filesystem identity for a path that may not exist yet: the real path when it does, else the
     *  nearest existing ancestor's real path re-joined with the missing tail. NoSuchFileException
     *  is the only absence signal (class law); any other IO failure fails the guard closed. */
    internal fun realOf(path: Path): Path {
        val parent = path.parent ?: return path
        return when (val resolved = resolveReal(path)) {
            is ResolvedPath.Found -> resolved.path
            is ResolvedPath.Absent -> realOf(parent).resolve(path.fileName)
        }
    }

    private fun resolveReal(path: Path): ResolvedPath = try {
        ResolvedPath.Found(path.toRealPath())
    } catch (failure: NoSuchFileException) {
        ResolvedPath.Absent(failure)
    }

    private sealed class ResolvedPath {
        data class Found(val path: Path) : ResolvedPath()

        data class Absent(val failure: NoSuchFileException) : ResolvedPath()
    }

    internal fun replaceWithSymlink(src: Path, dst: Path) {
        if (Files.isDirectory(dst, NOFOLLOW_LINKS) && !dst.isSymbolicLink()) {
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
