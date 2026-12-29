// NEW: server mode (docs/specs/server-mode.md, F5, ledger-export). The target `[server.export] to` names, built as the
// daemon opens: `file:///dir` is a folder, `s3://bucket/prefix` a bucket at `endpoint` (AWS's own for `region` when
// none is set), path-style or virtual-hosted as `path_style` says. Boot has already refused a `to` that is neither.
package splice.server.export

import kotlinx.coroutines.CoroutineDispatcher
import splice.core.topology.FILE_SCHEME
import splice.core.topology.S3_SCHEME
import splice.core.topology.ServerExport
import java.nio.file.Path

internal class ExportTargets(private val io: CoroutineDispatcher) {
    /** The target [export] names, its bucket signed with the key [reach] reads; null when [export] names none. */
    fun of(export: ServerExport, reach: BucketReach): ExportTarget? {
        val to = export.to.trim()
        return when {
            to.startsWith(FILE_SCHEME) -> FolderTarget(Path.of(to.removePrefix(FILE_SCHEME)), io)
            to.startsWith(S3_SCHEME) -> {
                val address = BucketAddress(export.region, export.endpoint, export.pathStyle)
                BucketTarget(address.place(to.removePrefix(S3_SCHEME)), reach, io)
            }
            else -> null
        }
    }
}
