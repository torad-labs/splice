// Desktop's stdio bridge and standalone sync commands cannot ask a running Mode or Mod for its name.
// The daemon records only the names it offers Desktop, never addresses, tool payloads or credentials.
package splice.desktop.setup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import splice.client.mcp.OwnMcpServers
import splice.core.util.JsonScalars
import splice.modes.api.ModeCaller
import splice.mods.ModNames
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** The daemon publishes [live] names into [stateDir]. The other processes read that same record. */
public class DesktopOwnMcp(stateDir: Path, private val live: OwnMcpServers? = null) {
    private val record = stateDir.resolve(DESKTOP_OWN_MCP_FILE)

    /** The servers' names, in name order. The daemon's reading is recorded first, so the bridge and every command
     *  that writes Desktop's configuration read the same names; writing the record throws IOException. Legacy
     *  `<name>-<8hex>` project tags are pruned on every sync. */
    public fun names(): List<String> {
        val stored = stored()
        val servers = live
        if (servers == null) {
            val clean = stored.filterNot(ModNames::isLegacyProjectName)
            if (clean != stored) write(clean)
            return clean
        }
        // Desktop runs no head here: the door picks one per turn.
        val names = servers.names("", ModeCaller.DESKTOP.wire)
        if (names != stored) write(names)
        return names
    }

    /** The names the daemon last recorded; none when it recorded none or the record can't be read as one. */
    public fun recorded(): List<String> = stored().filterNot(ModNames::isLegacyProjectName)

    private fun stored(): List<String> {
        if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val held = JsonScalars.objectOrNull(Json, Files.readString(record))
        return (held?.get(DESKTOP_OWN_MCP_KEY) as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)
    }

    /** [names] recorded, owner-only; the record taken away when there are none. */
    private fun write(names: List<String>) {
        if (names.isEmpty()) {
            Files.deleteIfExists(record)
            return
        }
        val body = buildJsonObject { put(DESKTOP_OWN_MCP_KEY, JsonArray(names.map(::JsonPrimitive))) }
        SecureFile.writeAtomic0600(record, body.toString())
    }
}

// The record's name in the state folder, and its one key.
private const val DESKTOP_OWN_MCP_FILE = "desktop-own-mcp.json"
private const val DESKTOP_OWN_MCP_KEY = "servers"
