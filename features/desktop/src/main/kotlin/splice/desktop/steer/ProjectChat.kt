package splice.desktop.steer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.UserHome
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.desktop.DesktopPayloadDigest
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.storage.process.SessionRegistrationFiles
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID

// The local id, not the cli id, supplies Desktop's eight-character directory name.
private const val CHAT_DIRECTORY_CHARS = 8
private const val PROJECT_ID_CHARS = 28
private const val PROJECT_ACCOUNT_DEPTH = 3

/** The existing HostLoop session. Never take a program, working directory or model from an inbox frame. */
internal class ProjectChat(
    val cli: String,
    val peer: String,
    val profile: Path,
    val directory: Path,
    val model: String,
    val busy: Boolean,
    val hasOpenCard: Boolean,
) {
    val cwd: Path = directory.resolve("host-cwd")
    val config: Path = directory.resolve(UserHome.CLAUDE_DIR)

    fun hasTranscript(): Boolean = Files.isRegularFile(config.resolve("projects/session/$cli.jsonl"), NOFOLLOW_LINKS)

    fun hosts(): List<String> {
        val records = config.resolve("sessions")
        if (!Files.isDirectory(records, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(records, SessionRegistrationFiles).use { paths ->
            paths.mapNotNull(::liveRegistration)
        }
    }

    private fun liveRegistration(file: Path): String? {
        val pid = SessionRegistrationFiles.pid(file) ?: return null
        if (pid <= 0 || ProcessHandle.of(pid).isEmpty) return null
        return try {
            val row = JsonScalars.strictObjectOrNull(Json, Files.readString(file))
            JsonScalars.str(row, "status")?.takeIf { JsonScalars.str(row, "sessionId") == cli }
        } catch (gone: NoSuchFileException) {
            HandledFailures.record("desktop.project.registration_ended", gone)
            null
        }
    }

    /** Desktop keeps one downloaded executable per version and build. Use the version this chat actually ran. */
    fun program(): Path? {
        val audit = directory.resolve("audit.jsonl")
        if (!Files.isRegularFile(audit, NOFOLLOW_LINKS)) return null
        val version = Files.newBufferedReader(audit).useLines { lines ->
            lines.filter { "claude_code_version" in it }
                .mapNotNull { JsonScalars.strictObjectOrNull(Json, it) }
                .filter { JsonScalars.str(it, "subtype") == "init" && JsonScalars.str(it, "session_id") == cli }
                .mapNotNull { JsonScalars.str(it, "claude_code_version") }.lastOrNull()
        } ?: return null
        if (!version.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+"))) return null
        val versions = profile.resolve("claude-code").resolve(version)
        if (!Files.isDirectory(versions, NOFOLLOW_LINKS)) return null
        return Files.newDirectoryStream(versions).use { dirs ->
            dirs.map { it.resolve("claude") }.singleOrNull(::installed)
        }
    }

    private fun installed(program: Path): Boolean {
        if (!Files.isRegularFile(program, NOFOLLOW_LINKS) || !Files.isExecutable(program)) return false
        val receipt = program.resolveSibling(".payload")
        if (program.toRealPath() != program || !Files.isRegularFile(receipt, NOFOLLOW_LINKS)) return false
        val payload = JsonScalars.strictObjectOrNull(Json, Files.readString(receipt)) ?: return false
        return DesktopPayloadDigest.matches(program, payload)
    }
}

internal class ProjectChats(private val paths: SignedSteerPaths) {
    private val liveness = DesktopProjectChatLiveness()
    private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

    fun find(target: String): ProjectChat? = paths.desktopProfiles().flatMap { profile ->
        val root = profile.resolve("local-agent-mode-sessions")
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return@flatMap emptyList()
        Files.walk(root, PROJECT_ACCOUNT_DEPTH).use { files ->
            files.filter { it.fileName.toString().startsWith("local_") && it.toString().endsWith(".json") }
                .toList().mapNotNull { chat(profile, it, target) }
        }
    }.singleOrNull()

    private fun chat(profile: Path, file: Path, target: String): ProjectChat? {
        val row = hostLoop(file) ?: return null
        val local = JsonScalars.str(row, "sessionId") ?: return null
        val cli = JsonScalars.str(row, "cliSessionId")?.takeIf(uuid::matches) ?: return null
        val space = row.getValue("spaceId")
        val suffix = UUID.nameUUIDFromBytes("$file:$space".toByteArray()).toString().replace("-", "")
        val peer = "dp-" + suffix.take(PROJECT_ID_CHARS)
        if (target !in setOf(local, cli, peer)) return null
        return selected(profile, file, row, cli, peer)
    }

    private fun hostLoop(file: Path): JsonObject? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val row = JsonScalars.strictObjectOrNull(Json, Files.readString(file)) ?: return null
        if (row["hostLoopMode"] != JsonPrimitive(true)) return null
        if (JsonScalars.str(row, "spaceId").isNullOrBlank()) return null
        val local = JsonScalars.str(row, "sessionId")
        return row.takeIf { file.fileName.toString() == "$local.json" }
    }

    private fun selected(profile: Path, file: Path, row: JsonObject, cli: String, peer: String): ProjectChat? {
        val id = file.fileName.toString().removePrefix("local_").removeSuffix(".json")
        if (!uuid.matches(id)) return null
        val dir = file.resolveSibling(id.take(CHAT_DIRECTORY_CHARS))
        val model = JsonScalars.str(row, "model")?.takeIf(String::isNotBlank) ?: return null
        val chat = ProjectChat(
            cli,
            peer,
            profile,
            dir,
            model,
            busy = row["turnUnderWay"] == JsonPrimitive(true),
            hasOpenCard = row["hasOpenCard"] == JsonPrimitive(true),
        )
        if (!Files.isDirectory(chat.cwd, NOFOLLOW_LINKS) || chat.cwd.toRealPath() != chat.cwd) return null
        return chat.takeIf { liveness.isLive(peer, it.cwd.toString()) }
    }
}
