package splice.sessions.peerhost.owner

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val HOST_CWD_NAME: String = "host-cwd"
private const val SESSIONS_DIR_NAME: String = "local-agent-mode-sessions"
private const val SPACES_JSON: String = "spaces.json"
private const val SHORT_ID_LENGTH: Int = 8
private const val SPACE_ID = "spaceId"

/** Only CURRENT permits handoff. The bridge must not redirect a queued message under the old signature. */
public enum class ProjectChatStatus(public val reason: String?) {
    CURRENT(null),
    CHANGED("session_changed"),
    ARCHIVED("archived"),
    GONE("gone"),
    UNAVAILABLE("unavailable"),
}

/** A thread and the main chat that Desktop recorded for it in this account and Project. */
public data class DesktopThread(val session: String, val main: String, val mainCli: String?)

/**
 * Checks whether a Desktop project chat (`dp-...`) still exists and is not archived.
 *
 * A project chat's Claude Code process may exit while idle; the chat's peer address stays live as long as its
 * `local_*.json` record and parent space in `spaces.json` exist and are unarchived. Transient I/O or JSON parse
 * errors are treated as live so mid-write races never spuriously revoke an active chat.
 */
public class DesktopProjectChatLiveness {
    private val records = DesktopChatRecord()

    public fun isLive(peerName: String, cwd: String?): Boolean {
        val location = desktopChatLocation(peerName, cwd) ?: return true
        return checkAccountDir(location.accountDir, location.shortId, peerName)
    }

    /** Unlike a liveness check, a relay needs positive evidence for both ends. */
    public fun thread(peerName: String, cwd: String?): DesktopThread? {
        val at = desktopChatLocation(peerName, cwd) ?: return null
        val candidates = scanCandidates(at.accountDir, at.shortId) ?: return null
        val chat = findMatchingChat(candidates, peerName)?.let { hostChat(it.chat, it.fileName) } ?: return null
        val parent = JsonScalars.str(chat, "mainChatSessionId")?.takeIf(localId::matches) ?: return null
        return threadIn(at.accountDir, chat, parent)
    }

    private val localId = Regex("local_[a-fA-F0-9-]{36}")

    private fun threadIn(account: Path, chat: JsonObject, parent: String): DesktopThread? {
        val session = JsonScalars.str(chat, "sessionId") ?: return null
        val file = account.resolve("$parent.json")
        val entry = file.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }?.let(::readJsonOrNull)
        val main = hostChat(entry, parent) ?: return null
        if (session == parent || JsonScalars.str(main, "sessionType") != "main_chat") return null
        val space = chat[SPACE_ID]
        if (main[SPACE_ID] != space || !spaceIsLive(account.resolve(SPACES_JSON), space)) return null
        return DesktopThread(session, parent, JsonScalars.str(main, "cliSessionId"))
    }

    private fun hostChat(chat: JsonObject?, session: String?): JsonObject? = chat?.takeIf {
        it["hostLoopMode"] == JsonPrimitive(true) && !isArchived(it) && JsonScalars.str(it, "sessionId") == session
    }

    /** Dispatch requires a positive match, not the tolerant “possibly alive” used during discovery. */
    public fun matchesProject(file: Path, space: String, cli: String): Boolean =
        projectStatus(file, space, cli) == ProjectChatStatus.CURRENT

    public fun projectStatus(file: Path, space: String, cli: String): ProjectChatStatus {
        val chat = readJsonOrNull(file) ?: return ProjectChatStatus.UNAVAILABLE
        val id = file.fileName.toString().removeSuffix(".json")
        if (chat[SPACE_ID] != JsonPrimitive(space) || chat["sessionId"] != JsonPrimitive(id)) {
            return ProjectChatStatus.GONE
        }
        if (isArchived(chat)) return ProjectChatStatus.ARCHIVED
        val project = spaceStatus(file.resolveSibling(SPACES_JSON), space)
        if (project != ProjectChatStatus.CURRENT) return project
        return sessionStatus(file.parent, chat, cli)
    }

    private fun sessionStatus(account: Path, chat: JsonObject, cli: String): ProjectChatStatus {
        if (chat["hostLoopMode"] != JsonPrimitive(true)) return ProjectChatStatus.UNAVAILABLE
        if (chat["sessionType"] != JsonPrimitive("main_chat")) {
            val parent = JsonScalars.str(chat, "mainChatSessionId")?.takeIf(localId::matches)
            if (parent == null || threadIn(account, chat, parent) == null) return ProjectChatStatus.UNAVAILABLE
        }
        val session = JsonScalars.strIfString(chat["cliSessionId"])
        return when {
            session.isBlank() -> ProjectChatStatus.UNAVAILABLE
            session != cli -> ProjectChatStatus.CHANGED
            else -> ProjectChatStatus.CURRENT
        }
    }

    private fun spaceStatus(file: Path, space: String): ProjectChatStatus {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return ProjectChatStatus.UNAVAILABLE
        val spaces = readJsonOrNull(file)?.get("spaces") as? JsonArray ?: return ProjectChatStatus.UNAVAILABLE
        val project = spaces.filterIsInstance<JsonObject>().singleOrNull { it["id"] == JsonPrimitive(space) }
            ?: return ProjectChatStatus.GONE
        return if (isArchived(project)) ProjectChatStatus.ARCHIVED else ProjectChatStatus.CURRENT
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
        chat != null && !isArchived(chat) && spaceIsLive(accountDir.resolve(SPACES_JSON), chat[SPACE_ID])

    private data class ChatLookup(
        val chat: JsonObject? = null,
        val fileName: String? = null,
        val transientFailure: Boolean = false,
    )

    private fun findMatchingChat(candidates: List<Path>, peerName: String): ChatLookup? {
        for (file in candidates) {
            val chat = readJsonOrNull(file) ?: return ChatLookup(transientFailure = true)
            val spaceId = chat[SPACE_ID] ?: continue
            if (records.peerName(file, spaceId) == peerName) {
                return ChatLookup(chat, file.fileName.toString().removeSuffix(".json"))
            }
        }
        return null
    }

    private fun spaceIsLive(spacesFile: Path, spaceId: JsonElement?): Boolean {
        if (spaceId == null || !Files.isRegularFile(spacesFile, NOFOLLOW_LINKS)) return true
        val root = readJsonOrNull(spacesFile) ?: return true
        val spaces = root["spaces"] as? JsonArray ?: return true
        val space = spaces.firstOrNull { (it as? JsonObject)?.get("id") == spaceId } as? JsonObject
        // An entry that is no space may be this one, so only a list read whole says that the space is gone.
        return if (space == null) spaces.any { it !is JsonObject } else !records.hasArchivedAt(space)
    }

    private fun isArchived(chat: JsonObject): Boolean =
        chat["isArchived"] == JsonPrimitive(true) || records.hasArchivedAt(chat)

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
