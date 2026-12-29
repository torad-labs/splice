package splice.sessions.peerhost.owner

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.RegisterOutcome
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

private const val ACCOUNT_WALK_DEPTH: Int = 3
private const val DISCOVERY_PREFIX_LENGTH: Int = 8
private const val DISCOVERY_LABEL_LENGTH: Int = 48
private const val DISCOVERY_SUFFIX_LENGTH: Int = 28
private const val DISCOVERY_HOST_CWD: String = "host-cwd"
private const val DISCOVERY_SPACES_JSON: String = "spaces.json"
private const val DISCOVERY_SESSIONS_DIR: String = "local-agent-mode-sessions"
private const val CLAUDE_PROFILE_NAME: String = "Claude-3p"
private const val CLAUDE_SPLICE_DIR: String = "claude-splice"

/**
 * Registers every unarchived Claude Desktop project chat (`dp-...`) found on disk when the daemon starts,
 * so chats whose CLI process ended before the daemon booted are immediately reachable as peers.
 */
public class DesktopProjectChatDiscovery(
    private val env: EnvReader,
    private val log: LogSink,
) {
    private val uuidRegex = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private val accountRegex = Regex("[0-9a-f]{8}/[0-9a-f]{8}")
    private val labelSanitize = Regex("[^a-z0-9]+")

    private data class DiscoveredChat(val name: String, val label: String, val cwd: Path)

    /**
     * Looks up a single unarchived Desktop project chat matching [peerName] on disk and registers it in [store].
     * Returns the registration, the one already there included, or why the store refused it; null when no unarchived
     * chat has that name.
     */
    public suspend fun registerIfPresent(store: PeerStore, peerName: String): PeerRegistration? {
        if (!peerName.startsWith("dp-")) return null
        store.get(peerName)?.let {
            return PeerRegistration.Registered(it, store.keyFile(peerName), RegisterOutcome.SAME)
        }
        val match = profiles().asSequence()
            .flatMap { scanProfile(it).asSequence() }
            .firstOrNull { it.name == peerName }
            ?: return null
        val request = PeerRequest(
            name = match.name,
            cwd = match.cwd.toString(),
            sendTo = listOf("*"),
            label = PeerLabel(displayName = match.label),
        )
        val outcome = store.register(request, emptySet())
        val name = LogSafe.str(match.name)
        when (outcome) {
            is PeerRegistration.Registered -> log("[peers] registered Desktop project chat $name on demand\n")
            is PeerRegistration.Refused ->
                log("[peers] Desktop project chat $name not registered (${LogSafe.str(outcome.reason)})\n")
        }
        return outcome
    }

    private fun profiles(): List<Path> {
        val xdg = env("XDG_CONFIG_HOME")?.trim()?.takeIf(String::isNotEmpty)?.let(Path::of)
            ?: UserHome.dir(env).resolve(".config")
        return listOf(
            xdg.resolve(CLAUDE_SPLICE_DIR).resolve(CLAUDE_PROFILE_NAME),
            xdg.resolve(CLAUDE_PROFILE_NAME),
        )
    }

    private fun scanProfile(profile: Path): List<DiscoveredChat> {
        val sessions = profile.resolve(DISCOVERY_SESSIONS_DIR)
        if (!Files.isDirectory(sessions, NOFOLLOW_LINKS)) return emptyList()
        return try {
            Files.walk(sessions, ACCOUNT_WALK_DEPTH).use { paths ->
                paths.filter { it.fileName?.toString() == DISCOVERY_SPACES_JSON }
                    .filter { accountRegex.matches(sessions.relativize(it.parent).toString()) }
                    .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                    .toList()
                    .flatMap(::scanAccount)
            }
        } catch (failure: IOException) {
            HandledFailures.record("peer_discovery.desktop_profile_walk", failure)
            emptyList()
        }
    }

    private fun scanAccount(spacesFile: Path): List<DiscoveredChat> {
        val spaces = readUnarchivedSpaces(spacesFile)
        if (spaces.isEmpty()) return emptyList()
        return try {
            Files.newDirectoryStream(spacesFile.parent, "local_*.json").use { files ->
                files.mapNotNull { file -> parseChat(file, spaces) }
            }
        } catch (failure: IOException) {
            HandledFailures.record("peer_discovery.desktop_account_scan", failure)
            emptyList()
        }
    }

    private fun readUnarchivedSpaces(spacesFile: Path): List<JsonObject> {
        val root = readJsonOrNull(spacesFile) ?: return emptyList()
        return root["spaces"]?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            ?.filter { !hasArchivedAt(it) && text(it, "id") != null }
            .orEmpty()
    }

    private fun parseChat(file: Path, spaces: List<JsonObject>): DiscoveredChat? {
        val local = file.fileName.toString().removePrefix("local_").removeSuffix(".json")
        val hostCwd = validHostCwd(file, local) ?: return null
        val chat = readJsonOrNull(file)?.takeIf { isActiveProjectChat(it, local) } ?: return null
        val space = spaces.singleOrNull { it["id"] == chat["spaceId"] } ?: return null
        val suffix = UUID.nameUUIDFromBytes("$file:${chat["spaceId"]}".toByteArray())
            .toString()
            .replace("-", "")
            .take(DISCOVERY_SUFFIX_LENGTH)
        return DiscoveredChat("dp-$suffix", buildLabel(space, chat, local), hostCwd)
    }

    private fun validHostCwd(file: Path, local: String): Path? {
        if (!uuidRegex.matches(local) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val hostCwd = file.resolveSibling(local.take(DISCOVERY_PREFIX_LENGTH)).resolve(DISCOVERY_HOST_CWD)
        return hostCwd.takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) }
    }

    private fun isActiveProjectChat(chat: JsonObject, local: String): Boolean =
        text(chat, "sessionId") == "local_$local" &&
            chat["isArchived"] == JsonPrimitive(false) &&
            !hasArchivedAt(chat) &&
            chat["hostLoopMode"] == JsonPrimitive(true)

    private fun buildLabel(space: JsonObject, chat: JsonObject, local: String): String {
        val raw = listOfNotNull(text(space, "name"), text(chat, "title"))
            .joinToString("-")
            .lowercase()
            .replace(labelSanitize, "-")
            .take(DISCOVERY_LABEL_LENGTH)
            .trim('-')
        return "project-$raw-${local.take(DISCOVERY_PREFIX_LENGTH)}"
    }

    private fun hasArchivedAt(obj: JsonObject): Boolean =
        "archivedAt" in obj && obj["archivedAt"] != JsonPrimitive(null)

    private fun text(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun readJsonOrNull(file: Path): JsonObject? = try {
        Json.parseToJsonElement(Files.readString(file)).jsonObject
    } catch (failure: IOException) {
        HandledFailures.record("peer_discovery.desktop_read", failure)
        log("[peers] skipped unreadable ${LogSafe.str(file.fileName.toString())}\n")
        null
    } catch (failure: SerializationException) {
        HandledFailures.record("peer_discovery.desktop_parse", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("peer_discovery.desktop_shape", failure)
        null
    }
}
