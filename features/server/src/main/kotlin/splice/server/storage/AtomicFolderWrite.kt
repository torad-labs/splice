// Shared owner-only atomic file write used by both server backup (FolderSnapshotTarget) and export (FolderTarget).
package splice.server.storage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal class AtomicFolderWrite(
    private val dir: Path,
    private val io: CoroutineDispatcher,
) {
    suspend fun put(key: String, bytes: ByteArray): String? = withContext(io) {
        val file = dir.resolve(key)
        try {
            Files.createDirectories(file.parent)
            SecureFile.writeAtomic0600(file, String(bytes, Charsets.UTF_8))
            null
        } catch (e: IOException) {
            "could not write $file: ${SafeFailureText.render(e)}"
        }
    }
}
