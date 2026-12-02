// NEW: server mode (docs/specs/server-mode.md, F14). Folder-backed durable snapshot target (`file:///dir`): writes
// owner-only atomically through SecureFile and reads back distinguishing missing from unreadable.
package splice.server.backup

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.util.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path

internal class FolderSnapshotTarget(
    private val dir: Path,
    private val io: CoroutineDispatcher,
) : SnapshotTarget {
    override suspend fun put(key: String, bytes: ByteArray): String? = withContext(io) {
        val file = dir.resolve(key)
        try {
            Files.createDirectories(file.parent)
            SecureFile.writeAtomic0600(file, String(bytes, Charsets.UTF_8))
            null
        } catch (e: IOException) {
            "could not write $file: ${SafeFailureText.render(e)}"
        }
    }

    override fun get(key: String): SnapshotRead {
        val dirFailure = checkDirectory()
        return dirFailure ?: readBytes(dir.resolve(key))
    }

    private fun checkDirectory(): SnapshotRead.Failed? = try {
        Files.newDirectoryStream(dir).use { }
        null
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("folder_snapshot_target.dir_absent", failure)
        SnapshotRead.Failed("backup directory does not exist: $dir")
    } catch (failure: NotDirectoryException) {
        HandledFailures.record("folder_snapshot_target.not_directory", failure)
        SnapshotRead.Failed("backup path is not a directory: $dir")
    } catch (e: IOException) {
        SnapshotRead.Failed("could not inspect backup directory $dir: ${SafeFailureText.render(e)}")
    }

    private fun readBytes(file: Path): SnapshotRead = try {
        SnapshotRead.Found(Files.readAllBytes(file))
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("folder_snapshot_target.read_absent", failure)
        if (Files.isSymbolicLink(file)) {
            SnapshotRead.Failed("backup snapshot symlink target is missing: $file")
        } else {
            SnapshotRead.Missing
        }
    } catch (e: IOException) {
        SnapshotRead.Failed("could not read $file: ${SafeFailureText.render(e)}")
    }
}
