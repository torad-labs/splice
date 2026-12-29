// NEW: server mode (docs/specs/server-mode.md, F14). Resolves `[server.backup] to` into a folder or S3 snapshot target.
package splice.server.backup

import kotlinx.coroutines.CoroutineDispatcher
import splice.core.topology.FILE_SCHEME
import splice.core.topology.S3_SCHEME
import splice.core.topology.ServerBackup
import splice.server.export.BucketAddress
import splice.server.export.BucketReach
import java.nio.file.Path

internal class SnapshotTargets(private val io: CoroutineDispatcher) {
    fun of(backup: ServerBackup, reach: BucketReach): SnapshotTarget? {
        val to = backup.to.trim()
        return when {
            to.startsWith(FILE_SCHEME) -> FolderSnapshotTarget(Path.of(to.removePrefix(FILE_SCHEME)), io)
            to.startsWith(S3_SCHEME) -> {
                val address = BucketAddress(backup.region, backup.endpoint, backup.pathStyle)
                BucketSnapshotTarget(address.place(to.removePrefix(S3_SCHEME)), reach, io)
            }
            else -> null
        }
    }
}
