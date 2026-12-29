// NEW: Dec 29, 2026: what discovery and the liveness check both read from a Claude Desktop project chat's files. A chat
// that one names and the other cannot match would be registered and then retired, so both use this.
package splice.sessions.peerhost.owner

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import java.util.UUID

internal const val DESKTOP_PEER_PREFIX: String = "dp-"
private const val DESKTOP_PEER_SUFFIX_LENGTH: Int = 28

internal class DesktopChatRecord {
    /** The peer name of the chat in [file], from the path as it is spelled there and its space's id as JSON. */
    fun peerName(file: Path, spaceId: JsonElement?): String {
        val suffix = UUID.nameUUIDFromBytes("$file:$spaceId".toByteArray())
            .toString()
            .replace("-", "")
            .take(DESKTOP_PEER_SUFFIX_LENGTH)
        return "$DESKTOP_PEER_PREFIX$suffix"
    }

    /** Whether a chat or a space has a time it was archived at. */
    fun hasArchivedAt(entry: JsonObject): Boolean =
        "archivedAt" in entry && entry["archivedAt"] != JsonPrimitive(null)
}
