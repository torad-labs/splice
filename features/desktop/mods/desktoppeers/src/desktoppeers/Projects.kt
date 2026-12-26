package desktoppeers

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.config.UserHome
import splice.core.util.DaemonLog
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerOwnerProcesses
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

internal object Fields {
    fun text(row: JsonObject, key: String): String? =
        (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun read(path: Path): JsonObject = Json.parseToJsonElement(Files.readString(path)).jsonObject
}

internal data class Project(
    val name: String,
    val label: String,
    val cwd: Path,
    val owner: NativeProcess,
)

/** Linux Desktop Project chats. No recursive search of user-controlled workspaces. */
internal class Projects(
    private val home: Path = UserHome.dir(),
    private val proc: Path = Path.of("/proc"),
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
) {
    private val profile = home.resolve(".config/claude-splice/Claude-3p")
    private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private val account = Regex("[0-9a-f]{8}/[0-9a-f]{8}")
    private val executable = Regex("claude-code/[^/]+/[0-9a-f]+/claude")

    private val accounts = profile.resolve("local-agent-mode-sessions")

    fun find(session: String): Project? {
        if (!uuid.matches(session) || !Files.isDirectory(accounts, NOFOLLOW_LINKS)) return null
        return Files.walk(accounts, ACCOUNT_DEPTH).use { paths ->
            paths.filter { it.fileName.toString() == "spaces.json" }
                .filter { account.matches(accounts.relativize(it.parent).toString()) }
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .toList().flatMap { chats(it, session) }.singleOrNull()
        }
    }

    private fun chats(index: Path, session: String): List<Project> {
        val spaces = Fields.read(index).getValue("spaces").jsonArray.map { it.jsonObject }
            .filter { "archivedAt" !in it || it["archivedAt"] == JsonPrimitive(null) }
            .filter { Fields.text(it, "id") != null }
        return Files.newDirectoryStream(index.parent, "local_*.json").use { files ->
            files.mapNotNull { file -> candidate(file, session, spaces) }
        }
    }

    private fun candidate(file: Path, session: String, spaces: List<JsonObject>): Project? = try {
        match(file, session, spaces)
    } catch (failure: IOException) {
        skipped(file, failure)
    } catch (failure: SerializationException) {
        skipped(file, failure)
    }

    private fun skipped(file: Path, failure: Exception): Project? {
        val tag = file.fileName.toString().removePrefix("local_").take(PREFIX_LENGTH)
        DaemonLog.write("[desktoppeers] Skipped $tag (${failure.javaClass.simpleName}); rechecking next request.\n")
        return null
    }

    private fun match(file: Path, session: String, spaces: List<JsonObject>): Project? {
        val local = file.fileName.toString().removePrefix("local_").removeSuffix(".json")
        if (!uuid.matches(local)) return null
        val dir = file.resolveSibling(local.take(PREFIX_LENGTH))
        val records = dir.resolve(".claude/sessions")
        if (!Files.isDirectory(records, NOFOLLOW_LINKS) || records.toRealPath() != records) return null
        val owner = Files.newDirectoryStream(records, "*.json").use { files ->
            files.mapNotNull { record -> owner(record, session, dir.resolve("host-cwd")) }.singleOrNull()
        } ?: return null
        return describe(file, session, spaces, owner)
    }

    private fun describe(file: Path, session: String, spaces: List<JsonObject>, owner: NativeProcess): Project? {
        val local = file.fileName.toString().removePrefix("local_").removeSuffix(".json")
        val dir = file.resolveSibling(local.take(PREFIX_LENGTH))
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val chat = Fields.read(file)
        val matches = Fields.text(chat, "sessionId") == "local_$local" && Fields.text(chat, "cliSessionId") == session
        if (!matches) return null
        if (chat["isArchived"] != JsonPrimitive(false) || chat["hostLoopMode"] != JsonPrimitive(true)) {
            return null
        }
        val space = spaces.singleOrNull { it["id"] == chat["spaceId"] } ?: return null
        val label = listOfNotNull(Fields.text(space, "name"), Fields.text(chat, "title"))
            .joinToString("-").lowercase().replace(Regex("[^a-z0-9]+"), "-").take(LABEL_LENGTH).trim('-')
        // A retitle preserves the inbox. Moving a chat to another project must not carry its mail across.
        val key = "$file:${chat["spaceId"]}"
        val suffix = UUID.nameUUIDFromBytes(key.toByteArray()).toString().replace("-", "").take(SUFFIX_LENGTH)
        return Project("dp-$suffix", "project-$label-${local.take(PREFIX_LENGTH)}", dir.resolve("host-cwd"), owner)
    }

    private fun owner(record: Path, session: String, cwd: Path): NativeProcess? {
        val pid = record.fileName.toString().removeSuffix(".json").toLongOrNull() ?: return null
        if (!Files.isRegularFile(record, NOFOLLOW_LINKS)) return null
        val row = Fields.read(record)
        if (!matchesRecord(row, session, pid, cwd)) return null
        val process = processes.capture(pid) ?: return null
        return process.takeIf { live(it, row, cwd) }
    }

    private fun matchesRecord(row: JsonObject, session: String, pid: Long, cwd: Path): Boolean {
        if (Fields.text(row, "sessionId") != session || Fields.text(row, "entrypoint") != "local-agent") return false
        if (row["pid"] != JsonPrimitive(pid) || Fields.text(row, "cwd") != cwd.toString()) return false
        return "messagingSocketPath" !in row
    }

    private fun live(process: NativeProcess, row: JsonObject, cwd: Path): Boolean {
        val pid = process.pid
        val live = proc.resolve(pid.toString())
        val exe = Files.readSymbolicLink(live.resolve("exe"))
        if (Fields.text(row, "procStart") != process.procStart) return false
        if (Fields.text(row, "pidDomain") != process.pidDomain) return false
        return executable.matches(profile.relativize(exe).toString()) &&
            Files.readSymbolicLink(live.resolve("cwd")) == cwd
    }
}

// why: Desktop indexes each chat by the first eight characters of its local UUID.
private const val PREFIX_LENGTH = 8

// why: leave room for the prefix and chat identifier in short peer displays.
private const val LABEL_LENGTH = 48

// why: fit a stable identifier plus dp- within the 32-character peer name limit.
private const val SUFFIX_LENGTH = 28

// why: two account directories and the spaces.json file, never chat workspaces.
private const val ACCOUNT_DEPTH = 3
