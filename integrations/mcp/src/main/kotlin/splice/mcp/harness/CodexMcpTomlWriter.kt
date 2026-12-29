// Direct file fallback for syncing Splice MCP servers into Codex `config.toml` when `codex app-server`
// RPC is unavailable (e.g. offline or Codex CLI not yet installed). Uses atomic 0600 writes and backups.
package splice.mcp.harness

import kotlinx.serialization.json.JsonObject
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileTarget
import java.nio.file.Files
import java.nio.file.Path

private const val CODEX_BACKUP_DIR = "native-codex-config-backups"

/** Updates `[mcp_servers.<name>]` entries directly in `<codexHome>/config.toml` with owner-only backups. */
public class CodexMcpTomlWriter(paths: StatePaths) {
    private val codec = CodexMcpTomlCodec()
    private val backups = McpConfigBackup(paths.stateDir.resolve(CODEX_BACKUP_DIR), "config.toml", "Codex MCP")

    /** Writes [entries] (Codex-shaped JSON entries) into [configFile]. Returns true when modified. */
    public fun sync(configFile: Path, entries: Map<String, JsonObject>): Boolean {
        if (entries.isEmpty()) return false
        val target = TopologyFileTarget.of(configFile)
        val existing = if (Files.isRegularFile(target)) Files.readString(target) else ""
        val updated = codec.upsert(existing, entries)
        if (updated == existing && Files.isRegularFile(target)) return false
        if (existing.isNotEmpty()) backups.keep(existing)
        SecureFile.writeAtomic0600(target, updated)
        return true
    }
}
