// NEW: Oct 28, 2026 (replacing the java process per peer): the files the daemon and the one peer-host
// process share under `<state dir>/peer-host/`. host.lock keeps a second host out, host.json names the host that runs
// and its build, and `start/<name>` asks the host of that build to serve a peer.
package splice.sessions.peerhost

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** What host.json says: the running host's pid and procStart, when it started, and its build. */
@Serializable
internal data class HostFile(
    public val pid: Long,
    public val procStart: String? = null,
    public val startedAt: Long,
    public val version: String,
)

internal class PeerHostFiles(stateDir: Path) {
    public val dir: Path = stateDir.resolve("peer-host")
    public val lock: Path = dir.resolve("host.lock")
    public val hostJson: Path = dir.resolve("host.json")
    private val requests: Path = dir.resolve("start")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** Asks the host of [build] to serve [name]; a host of another build leaves the request for its successor. */
    public fun request(name: String, build: String) {
        SecureFile.ownerOnlyDirectory(dir)?.let { error("the peer host's folder stays open: $it") }
        SecureFile.writeAtomic0600(requests.resolve(name), build)
    }

    /** The names asked of [build], each taken once. */
    public fun take(build: String): List<String> =
        pending(build).filter { claimed(it, build) }.map { it.fileName.toString() }

    /** Whether a request waits for [build]. */
    public fun waiting(build: String): Boolean = pending(build).isNotEmpty()

    /** The requests that name [build]. A name with a dot is no request: it is one still being written, or claimed. */
    private fun pending(build: String): List<Path> {
        if (!Files.exists(requests)) return emptyList()
        val asked = try {
            Files.list(requests).use { files -> files.toList() }
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("peer.host_files.list_requests_vanished", failure)
            emptyList()
        }
        return asked.filter { file -> file.fileName.toString().none { it == '.' } && read(file) == build }
    }

    /** Moves [request] aside before deciding on it: the daemon may have replaced it for a host of the next build since
     *  it was read, and that one goes back, unless a newer request took its place meanwhile. */
    private fun claimed(request: Path, build: String): Boolean {
        val claim = request.resolveSibling(".${request.fileName}.claim")
        Files.move(request, claim, StandardCopyOption.ATOMIC_MOVE)
        val asked = Files.readString(claim)
        if (asked != build) giveBack(request, asked)
        Files.delete(claim)
        return asked == build
    }

    private fun giveBack(request: Path, asked: String) {
        try {
            SecureFile.createNew0600(request, asked.toByteArray())
        } catch (failure: FileAlreadyExistsException) {
            HandledFailures.record("peer.host_files.newer_request", failure)
        }
    }

    private fun read(file: Path): String? =
        Cancellables.runCatchingCancellable { Files.readString(file) }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                HandledFailures.record("peer.host_files.read_request", failure)
                null
            },
        )

    internal fun host(): HostFile? {
        if (!Files.isRegularFile(hostJson)) return null
        return Cancellables.runCatchingCancellable {
            json.decodeFromString(HostFile.serializer(), Files.readString(hostJson))
        }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                HandledFailures.record("peer.host_files.read_host", failure)
                null
            },
        )
    }

    internal fun write(host: HostFile) {
        SecureFile.writeAtomic0600(hostJson, json.encodeToString(HostFile.serializer(), host))
    }
}
