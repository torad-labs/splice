package splice.desktop

import io.ktor.http.Headers
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.client.SESSION_HEADER
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.desktop.lane.TerminalCaller
import splice.head.port.ProjectWitness
import splice.head.port.VerifiedProject
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.storage.config.StatePaths
import splice.storage.process.LinuxProc
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/** Only DesktopDoor.answer, after checking the local door key. A key at the network listener is not enough. */
internal class DoorProjects(private val home: Path) {
    private val forwarded = setOf("forwarded", "x-real-ip", "via")
    private val registration = ProjectRegistration(home)

    public fun witness(call: ApplicationCall, caller: DoorCaller, body: JsonObject): ProjectWitness? {
        if (caller !is TerminalCaller && caller !is DesktopCaller) return null
        val id = session(call.request.headers, body) ?: return null
        val peer = call.request.local
        val socket = LinuxDoorSocket(peer.remoteAddress, peer.remotePort, peer.localAddress, peer.localPort)
        return DoorProject(id, socket, home, registration)
    }

    /** Claims select a record to verify. Ambiguity withholds extensions without changing normal turn routing. */
    internal fun session(headers: Headers, body: JsonObject): String? {
        if (headers.names().any { it.lowercase() in forwarded || it.startsWith("X-Forwarded-", true) }) return null
        val values = headers.getAll(SESSION_HEADER).orEmpty()
        val header = values.singleOrNull()
        if (values.size > 1 || header?.isBlank() == true) return null
        return agreed(header, body)
    }

    private fun agreed(header: String?, body: JsonObject): String? {
        val metadata = (body["metadata"] as? JsonObject)?.get("user_id") ?: return header
        val ids = JsonScalars.strictObjectOrNull(Json, JsonScalars.strIfString(metadata)) ?: return null
        val named = JsonScalars.strIfString(ids["session_id"])
        return named.takeIf { it.isNotBlank() }?.takeIf { header == null || header == it }
    }
}

/** Pin the first valid witness for the request. A reused TCP tuple, changed registration or replaced working
 *  directory cannot move a tool that was already offered to another process or project. */
internal class DoorProject(
    private val id: String,
    private val socket: LinuxDoorSocket,
    private val home: Path,
    private val registration: ProjectRegistration,
) : ProjectWitness {
    private data class Bound(val process: NativeProcess, val inode: String, val root: Path, val directory: String)

    private val offered = AtomicReference<Bound?>()

    override fun root(session: String, candidate: Path): VerifiedProject? {
        if (session != id || !candidate.isAbsolute) return null
        return Cancellables.runCatchingBestEffort {
            current(candidate)?.let { binding ->
                val pinned = offered.compareAndExchange(null, binding)
                VerifiedProject(binding.root, binding.directory).takeIf { pinned == null || pinned == binding }
            }
        }.getOrElse { failure ->
            HandledFailures.record("door.project.unavailable", failure)
            null
        }
    }

    private fun current(candidate: Path): Bound? {
        // The harness folder is only a cheap negative hint. No TCP, fd or process lookup for ordinary sessions.
        val mods = candidate.resolve(paths.modSource)
        if (!Files.isDirectory(mods, NOFOLLOW_LINKS) || !Files.isDirectory(mods.parent, NOFOLLOW_LINKS)) return null
        val root = candidate.toRealPath()
        if (root.parent == null || root == home.toRealPath()) return null
        return registration.trusted(id, root).mapNotNull { verified(it, root) }.singleOrNull()
    }

    /** [process] as the caller: on Linux only the one that holds this request's connection. */
    private fun verified(process: NativeProcess, root: Path): Bound? {
        if (!owners.live(process)) return null
        // macOS has no per-socket or working-directory lookup. The live registration Claude Code keeps for the
        // process and the operator's grant decide, as they decide Claude Code's own project servers and hooks.
        val linux = Files.isDirectory(proc.self)
        val inode = if (linux) socket.ownedBy(process.pid) ?: return null else ""
        val cwd = if (linux) proc.cwd(process.pid) else root
        val directory = Files.readAttributes(cwd, "basic:fileKey")["fileKey"]
        return directory?.takeIf { cwd.toRealPath() == root && owners.live(process) }
            ?.let { Bound(process, inode, root, it.toString()) }
    }
}

private val paths = StatePaths()
private val owners = PeerOwnerProcesses()
private val proc = LinuxProc()
