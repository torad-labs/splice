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

/** A chat's file in Desktop's folders, the local id in its name and the chat's own folder beside it. */
private data class ChatFile(val path: Path) {
    val local = path.fileName.toString().removePrefix("local_").removeSuffix(".json")
    val dir: Path = path.resolveSibling(local.take(PREFIX_LENGTH))
}

/** Linux Desktop Project chats across isolated (`claude-splice/Claude-3p`) and default (`Claude-3p`) profiles. */
internal class Projects(
    private val home: Path = UserHome.dir(),
    private val proc: Path = Path.of("/proc"),
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
    private val configBase: Path = home.resolve(".config"),
) {
    private val profiles = listOf(
        configBase.resolve("claude-splice/Claude-3p"),
        configBase.resolve("Claude-3p"),
    )
    private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private val account = Regex("[0-9a-f]{8}/[0-9a-f]{8}")
    private val executable = Regex("claude-code/[^/]+/[0-9a-f]+/claude")

    fun find(session: String): Project? {
        if (!uuid.matches(session)) return null
        return profiles.asSequence()
            .mapNotNull { profile -> findInProfile(profile, session) }
            .distinctBy { it.name }
            .singleOrNull()
    }

    private fun findInProfile(profile: Path, session: String): Project? {
        val accounts = profile.resolve("local-agent-mode-sessions")
        if (!Files.isDirectory(accounts, NOFOLLOW_LINKS)) return null
        return Files.walk(accounts, ACCOUNT_DEPTH).use { paths ->
            paths.filter { it.fileName.toString() == "spaces.json" }
                .filter { account.matches(accounts.relativize(it.parent).toString()) }
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .toList()
                .flatMap { chats(profile, it, session) }
                .singleOrNull()
        }
    }

    private fun chats(profile: Path, index: Path, session: String): List<Project> {
        val spaces = try {
            Fields.read(index)["spaces"]?.jsonArray?.mapNotNull { it as? JsonObject }
                ?.filter { "archivedAt" !in it || it["archivedAt"] == JsonPrimitive(null) }
                ?.filter { Fields.text(it, "id") != null }
                ?: return emptyList()
        } catch (failure: IOException) {
            skipped(index, failure)
            return emptyList()
        } catch (failure: SerializationException) {
            skipped(index, failure)
            return emptyList()
        } catch (failure: IllegalArgumentException) {
            skipped(index, failure)
            return emptyList()
        }
        return Files.newDirectoryStream(index.parent, "local_*.json").use { files ->
            files.mapNotNull { file -> candidate(profile, file, session, spaces) }
        }
    }

    private fun candidate(profile: Path, file: Path, session: String, spaces: List<JsonObject>): Project? = try {
        match(profile, file, session, spaces)
    } catch (failure: IOException) {
        skipped(file, failure)
    } catch (failure: SerializationException) {
        skipped(file, failure)
    } catch (failure: IllegalArgumentException) {
        skipped(file, failure)
    }

    private fun skipped(file: Path, failure: Exception): Project? {
        val tag = file.fileName.toString().removePrefix("local_").take(PREFIX_LENGTH)
        DaemonLog.write("[desktoppeers] Skipped $tag (${failure.javaClass.simpleName}); rechecking next request.\n")
        return null
    }

    private fun match(profile: Path, file: Path, session: String, spaces: List<JsonObject>): Project? {
        val chat = ChatFile(file)
        if (!uuid.matches(chat.local)) return null
        val records = chat.dir.resolve(".claude/sessions")
        if (!Files.isDirectory(records, NOFOLLOW_LINKS) || records.toRealPath() != records) return null
        val owner = Files.newDirectoryStream(records, "*.json").use { files ->
            files.mapNotNull { record -> safeOwner(profile, record, session, chat.dir.resolve("host-cwd")) }
                .singleOrNull()
        } ?: return null
        return describe(chat, session, spaces, owner)
    }

    private fun safeOwner(profile: Path, record: Path, session: String, cwd: Path): NativeProcess? = try {
        owner(profile, record, session, cwd)
    } catch (failure: IOException) {
        skipped(record, failure)
        null
    } catch (failure: SerializationException) {
        skipped(record, failure)
        null
    } catch (failure: IllegalArgumentException) {
        skipped(record, failure)
        null
    }

    private fun describe(file: ChatFile, session: String, spaces: List<JsonObject>, owner: NativeProcess): Project? {
        if (!Files.isRegularFile(file.path, NOFOLLOW_LINKS)) return null
        val chat = Fields.read(file.path)
        val matches =
            Fields.text(chat, "sessionId") == "local_${file.local}" && Fields.text(chat, "cliSessionId") == session
        if (!matches) return null
        if (chat["isArchived"] != JsonPrimitive(false) || chat["hostLoopMode"] != JsonPrimitive(true)) {
            return null
        }
        val space = spaces.singleOrNull { it["id"] == chat["spaceId"] } ?: return null
        val label = listOfNotNull(Fields.text(space, "name"), Fields.text(chat, "title"))
            .joinToString("-").lowercase().replace(Regex("[^a-z0-9]+"), "-").take(LABEL_LENGTH).trim('-')
        // A retitle preserves the inbox. Moving a chat to another project must not carry its mail across.
        val key = "${file.path}:${chat["spaceId"]}"
        val suffix = UUID.nameUUIDFromBytes(key.toByteArray()).toString().replace("-", "").take(SUFFIX_LENGTH)
        val name = "project-$label-${file.local.take(PREFIX_LENGTH)}"
        return Project("dp-$suffix", name, file.dir.resolve("host-cwd"), owner)
    }

    private fun owner(profile: Path, record: Path, session: String, cwd: Path): NativeProcess? {
        val pid = record.fileName.toString().removeSuffix(".json").toLongOrNull() ?: return null
        if (!Files.isRegularFile(record, NOFOLLOW_LINKS)) return null
        val row = Fields.read(record)
        if (!matchesRecord(row, session, pid, cwd)) return null
        val process = processes.capture(pid) ?: return null
        return process.takeIf { live(profile, it, row, cwd) }
    }

    private fun matchesRecord(row: JsonObject, session: String, pid: Long, cwd: Path): Boolean {
        if (Fields.text(row, "sessionId") != session || Fields.text(row, "entrypoint") != "local-agent") return false
        if (row["pid"] != JsonPrimitive(pid) || Fields.text(row, "cwd") != cwd.toString()) return false
        return "messagingSocketPath" !in row
    }

    private fun live(profile: Path, process: NativeProcess, row: JsonObject, cwd: Path): Boolean {
        val pid = process.pid
        val live = proc.resolve(pid.toString())
        val exe = Files.readSymbolicLink(live.resolve("exe"))
        if (Fields.text(row, "procStart") != process.procStart) return false
        if (Fields.text(row, "pidDomain") != process.pidDomain) return false
        return exe.startsWith(profile) &&
            executable.matches(profile.relativize(exe).toString()) &&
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
