// The copies splice keeps of a config file before something changes it, all in its own backups folder and named one
// way, so a person can put any of them back. TopologyWriter takes its own, under the lock it writes with; everything
// else asks TopologyBackup (0.8.0: the fix session and the settings prune each had their own copy of this).
package splice.topology

import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// why: 12 hex characters of the file's SHA-256, carried as the write's precondition token. Long
// enough that two concurrent edits cannot collide by accident, short enough to pass in a header.
internal const val HASH_PREFIX: Int = 12

/** V4-284: the one spelling of a backup's name, `<config name>.bak-<utc second>-<hash prefix>`, for the
 *  writers that make them and the daemon start that tightens the ones an older splice left beside the
 *  config. A name of any other shape is not splice's: nothing writes, caps or tightens it. */
public object TopologyBackupName {
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    public fun of(config: Path, at: Instant, hash: String): String = "${config.fileName}.bak-${stamp.format(at)}-$hash"

    public fun isBackupOf(config: Path, file: Path): Boolean =
        Regex(Regex.escape("${config.fileName}") + "\\.bak-\\d{8}T\\d{6}Z-[0-9a-f]{$HASH_PREFIX}")
            .matches(file.fileName.toString())
}

/** Copies to [backups], splice's own folder (StatePaths.configBackupsDir). */
public class TopologyBackup(private val backups: Path) {
    /** Copies [source] as it is now, owner-only, and answers where to. A file that cannot be read or copied throws, so
     *  nothing is changed without its copy. */
    public fun of(source: Path): Path {
        val bytes = Files.readAllBytes(source)
        val hash = TopologyLoader.sha256Hex(bytes).take(HASH_PREFIX)
        val _ = SecureFile.ownerOnlyDirectory(backups)
        val copy = backups.resolve(TopologyBackupName.of(source, Instant.now(), hash))
        SecureFile.writeAtomic0600(copy, bytes.toString(Charsets.UTF_8))
        return copy
    }
}
