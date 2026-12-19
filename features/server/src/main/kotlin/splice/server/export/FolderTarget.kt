// NEW: server mode (docs/specs/server-mode.md, F5, ledger-export). An export to a folder on this machine
// (`to = "file:///var/lib/splice-usage"`): each hour's file is replaced atomically and owner-only, so a reader never
// sees half an hour, and the folders under it are made as they are needed.
package splice.server.export

import kotlinx.coroutines.CoroutineDispatcher
import splice.server.storage.AtomicFolderWrite
import java.nio.file.Path

internal class FolderTarget(dir: Path, io: CoroutineDispatcher) : ExportTarget {
    private val writer = AtomicFolderWrite(dir, io)

    override suspend fun put(key: String, bytes: ByteArray): String? = writer.put(key, bytes)
}
