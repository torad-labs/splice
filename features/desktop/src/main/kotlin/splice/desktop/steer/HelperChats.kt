package splice.desktop.steer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.head.wire.LocalTool
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

private const val SHORT_CHAT = 8
private const val MAIN_PARENT = "mainChatSessionId"
private const val MARKER = "Local phone delivery step. No action needed.\n"

/** Only a current main in the exact same account can ask Desktop to start or contact one of its own threads. */
internal class HelperChats(private val paths: SignedSteerPaths) {
    private val chats = DesktopProjectChatLiveness()

    fun mainFile(main: ProjectAddress): Path? {
        val file = paths.projectFile(main.target) ?: return null
        if (!chats.matchesProject(file, main.space, main.session)) return null
        return file.takeIf { read(it)?.get("sessionType") == JsonPrimitive("main_chat") }
    }

    fun member(main: ProjectAddress, target: ProjectAddress): Path? {
        val parent = mainFile(main) ?: return null
        if (main == target) return parent
        if (main.space != target.space) return null
        val file = paths.projectFile(target.target)?.takeIf { it.parent == parent.parent } ?: return null
        return file.takeIf {
            chats.matchesProject(it, target.space, target.session) &&
                read(it)?.get(MAIN_PARENT) == JsonPrimitive(main.target)
        }
    }

    /** Desktop can return the native ID before its debounced session file contains the CLI init ID.
     * The first request still has to present the one-time brief AND own the CLI registration and socket
     * under this exact account and returned local ID. This exception never releases signed input. */
    fun workerFile(binding: ProjectBinding, address: ProjectAddress): Path? {
        val worker = requireNotNull(binding.worker)
        if (worker.target != address.target) return null
        if (worker.session != null && worker.session != address.session) return null
        val file = mainFile(binding.main)?.resolveSibling("${address.target}.json") ?: return null
        if (Files.notExists(file, NOFOLLOW_LINKS)) return file
        return file.takeIf { knownWorker(it, binding.main) }
    }

    private fun knownWorker(file: Path, main: ProjectAddress): Boolean {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return false
        val row = read(file) ?: return false
        return row[MAIN_PARENT] == JsonPrimitive(main.target) && row["spaceId"] == JsonPrimitive(main.space)
    }

    /** A permission can be waiting in an ordinary child, not just in the coordinator or its helper. */
    fun owner(main: ProjectAddress, cli: String): Path? {
        val parent = mainFile(main) ?: return null
        if (main.session == cli) return parent
        return Files.newDirectoryStream(parent.parent, "local_*.json").use { records ->
            records.asSequence().filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .filter { read(it)?.get("cliSessionId") == JsonPrimitive(cli) }
                .map { it.fileName.toString().removeSuffix(".json") }
                .mapNotNull { member(main, ProjectAddress(main.space, it, cli)) }
                .singleOrNull()
        }
    }

    fun stopped(worker: HelperThread): Boolean {
        val local = worker.target ?: return false
        val file = paths.projectFile(local) ?: return true
        val row = read(file) ?: return true
        return row["stoppedByPerson"] == JsonPrimitive(true) || row["untoldToMainChat"] == JsonPrimitive("stopped")
    }

    /** A read in this chat's own scratch cwd, never in an attached project or a user-selected file. */
    fun step(file: Path): LocalTool {
        val chat = file.resolveSibling(file.fileName.toString().removePrefix("local_").take(SHORT_CHAT))
        val cwd = chat.resolve("host-cwd")
        check(Files.isDirectory(cwd, NOFOLLOW_LINKS)) { "Desktop chat working directory is missing" }
        val marker = cwd.resolve(".splice-phone-step")
        if (Files.notExists(marker, NOFOLLOW_LINKS)) {
            Files.writeString(marker, MARKER, StandardOpenOption.CREATE_NEW)
        }
        check(Files.isRegularFile(marker, NOFOLLOW_LINKS) && Files.readString(marker) == MARKER) {
            "Desktop phone step file has changed"
        }
        return LocalTool("toolu_${UUID.randomUUID()}", "Read", buildJsonObject { put("file_path", marker.toString()) })
    }

    private fun read(file: Path): JsonObject? = JsonScalars.strictObjectOrNull(Json, Files.readString(file))
}
