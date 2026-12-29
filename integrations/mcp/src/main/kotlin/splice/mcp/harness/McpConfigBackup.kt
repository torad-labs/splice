package splice.mcp.harness

import splice.storage.io.SecureFile
import splice.storage.mcp.MCP_BACKUP_HASH_CHARS
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Keeps what another program's configuration [file] held before a write, once per content, owner-only in [dir].
 *  [owner] names whose backups they are in the refusals. */
internal class McpConfigBackup(private val dir: Path, private val file: String, private val owner: String) {
    fun keep(previous: String) {
        if (Files.isSymbolicLink(dir)) throw IOException("$owner backup directory must not be a link")
        SecureFile.ownerOnlyDirectory(dir)?.let { reason ->
            throw IOException("$owner backup directory is not owner-only: $reason")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(previous.toByteArray(Charsets.UTF_8))
        val target = dir.resolve("$file.bak-${HexFormat.of().formatHex(digest).take(MCP_BACKUP_HASH_CHARS)}")
        if (!Files.exists(target)) SecureFile.writeAtomic0600(target, previous)
    }
}
