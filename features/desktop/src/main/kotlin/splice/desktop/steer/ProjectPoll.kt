package splice.desktop.steer

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.UserHome
import splice.core.util.JsonScalars
import splice.desktop.LinuxDoorSocket
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.storage.process.LinuxProc
import splice.storage.process.SessionRegistrationFiles
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val CHAT_FOLDER_LENGTH = 8

/** The turn key opens hooks for all sessions. It does not by itself authorize collecting another chat's input. */
public fun interface ProjectOrigin {
    public fun owns(call: ApplicationCall, file: Path, session: String): Boolean
}

public class ProjectPoll(
    public val turn: String,
    private val call: ApplicationCall,
    private val origin: ProjectOrigin,
) {
    internal fun owns(file: Path, session: String): Boolean = origin.owns(call, file, session)
}

/** Resolve the local connection only against the signed chat's own CLI registrations, not caller-supplied paths. */
public class DesktopProjectOrigin : ProjectOrigin {
    private val proc = LinuxProc()
    private val owners = PeerOwnerProcesses()

    override fun owns(call: ApplicationCall, file: Path, session: String): Boolean {
        val peer = call.request.local
        val socket = LinuxDoorSocket(peer.remoteAddress, peer.remotePort, peer.localAddress, peer.localPort)
        val chat = file.resolveSibling(file.fileName.toString().removePrefix("local_").take(CHAT_FOLDER_LENGTH))
        val directory = chat.resolve(UserHome.CLAUDE_DIR).resolve("sessions")
        val cwd = chat.resolve("host-cwd")
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || !Files.isDirectory(cwd, NOFOLLOW_LINKS)) return false
        return Files.newDirectoryStream(directory, SessionRegistrationFiles).use { files ->
            files.asSequence().mapNotNull { registered(it, session) }
                .filter { socket.ownedBy(it.pid) != null }
                .any { Files.isSameFile(proc.cwd(it.pid), cwd) && owners.live(it) }
        }
    }

    private fun registered(file: Path, session: String): NativeProcess? {
        val pid = SessionRegistrationFiles.pid(file) ?: return null
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val row = JsonScalars.strictObjectOrNull(Json, Files.readString(file)) ?: return null
        if (row["sessionId"] != JsonPrimitive(session) || row["pid"] != JsonPrimitive(pid)) return null
        val process = NativeProcess(
            pid,
            JsonScalars.strOrEmpty(row["procStart"]),
            JsonScalars.strIfString(row["pidDomain"]),
        )
        return process.takeIf(owners::live)
    }
}
