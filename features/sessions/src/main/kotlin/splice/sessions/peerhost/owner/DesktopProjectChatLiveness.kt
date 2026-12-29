package splice.sessions.peerhost.owner

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

private const val DESKTOP_PEER_PREFIX: String = "dp-"
private const val DESKTOP_PEER_SUFFIX_LENGTH: Int = 28
private const val HOST_CWD_NAME: String = "host-cwd"
private const val SESSIONS_DIR_NAME: String = "local-agent-mode-sessions"
private const val SPACES_JSON: String = "spaces.json"
private const val SHORT_ID_LENGTH: Int = 8

/**
 * Checks whether a Desktop project chat (`dp-...`) still exists and is not archived.
 *
 * A project chat's Claude Code process may exit while idle; the chat's peer address stays live as long as its
 * `local_*.json` record and parent space in `spaces.json` exist and are unarchived. Transient I/O or JSON parse
 * errors are treated as live so mid-write races never spuriously revoke an active chat.
 */
public class DesktopProjectChatLiveness {
    public fun isLive(peerName: String, cwd: String?): Boolean {
        val location = desktopChatLocation(peerName, cwd) ?: return true
        return checkAccountDir(location.accountDir, location.shortId, peerName)
    }

    private data class ChatLocation(val accountDir: Path, val shortId: String)

    private fun desktopChatLocation(peerName: String, cwd: String?): ChatLocation? {
        val cwdPath = cwd?.takeIf { peerName.startsWith(DESKTOP_PEER_PREFIX) && it.isNotBlank() }?.let(Path::of)
            ?: return null
        val chatDir = cwdPath.takeIf { it.fileName?.toString() == HOST_CWD_NAME }?.parent ?: return null
        val shortId = chatDir.fileName?.toString()?.takeIf { it.length == SHORT_ID_LENGTH } ?: return null
        val accountDir = chatDir.parent?.takeIf(::isDesktopAccountDir) ?: return null
        return ChatLocation(accountDir, shortId)
    }

    private fun isDesktopAccountDir(accountDir: Path): Boolean {
        if (Files.isRegularFile(accountDir.resolve(SPACES_JSON), NOFOLLOW_LINKS)) return true
        var current: Path? = accountDir
        while (current != null) {
            if (current.fileName?.toString() == SESSIONS_DIR_NAME) return true
            current = current.parent
        }
        return false
    }

    private fun checkAccountDir(accountDir: Path, shortId: String, peerName: String): Boolean {
        if (!Files.isDirectory(accountDir, NOFOLLOW_LINKS)) return false
        val candidates = scanCandidates(accountDir, shortId) ?: return true
        val match = findMatchingChat(candidates, peerName) ?: return false
        return match.transientFailure || isChatAndSpaceLive(accountDir, match.chat)
    }

    private fun scanCandidates(accountDir: Path, shortId: String): List<Path>? = try {
        Files.newDirectoryStream(accountDir, "local_$shortId*.json").use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.toList()
        }
    } catch (failure: IOException) {
        HandledFailures.record("peer_owner.desktop_chat_scan", failure)
        null
    }

    private fun isChatAndSpaceLive(accountDir: Path, chat: JsonObject?): Boolean =
        chat != null && !isArchived(chat) && spaceIsLive(accountDir.resolve(SPACES_JSON), chat["spaceId"])

    private data class ChatLookup(val chat: JsonObject? = null, val transientFailure: Boolean = false)

    private fun findMatchingChat(candidates: List<Path>, peerName: String): ChatLookup? {
        for (file in candidates) {
            val chat = readJsonOrNull(file) ?: return ChatLookup(transientFailure = true)
            val spaceId = chat["spaceId"] ?: continue
            val suffix = UUID.nameUUIDFromBytes("$file:$spaceId".toByteArray())
                .toString()
                .replace("-", "")
                .take(DESKTOP_PEER_SUFFIX_LENGTH)
            if ("$DESKTOP_PEER_PREFIX$suffix" == peerName) return ChatLookup(chat = chat)
        }
        return null
    }

    private fun spaceIsLive(spacesFile: Path, spaceId: JsonElement?): Boolean {
        if (spaceId == null || !Files.isRegularFile(spacesFile, NOFOLLOW_LINKS)) return true
        val root = readJsonOrNull(spacesFile) ?: return true
        val spaces = root["spaces"] as? JsonArray ?: return true
        val space = spaces.firstOrNull { (it as? JsonObject)?.get("id") == spaceId } as? JsonObject
        // An entry that is no space may be this one, so only a list read whole says that the space is gone.
        return if (space == null) spaces.any { it !is JsonObject } else !hasArchivedAt(space)
    }

    private fun isArchived(chat: JsonObject): Boolean =
        chat["isArchived"] == JsonPrimitive(true) || hasArchivedAt(chat)

    private fun hasArchivedAt(obj: JsonObject): Boolean =
        "archivedAt" in obj && obj["archivedAt"] != JsonPrimitive(null)

    private fun readJsonOrNull(file: Path): JsonObject? = try {
        Json.parseToJsonElement(Files.readString(file)).jsonObject
    } catch (failure: IOException) {
        HandledFailures.record("peer_owner.desktop_chat_read", failure)
        null
    } catch (failure: SerializationException) {
        HandledFailures.record("peer_owner.desktop_chat_parse", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("peer_owner.desktop_chat_shape", failure)
        null
    }
}
