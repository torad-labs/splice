// What the gateway peer tests share: one Claude Code session on a machine, as its registry and its inbox socket are to
// a daemon whose home is that machine's. The test is the session: it reads what arrives on the socket.
package splice.app.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertInstanceOf
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.helper.SocketBind
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** A session named [name] with the id [id], registered under [home] and listening on a socket of its own in
 *  [sockets]. A registration is named for its process, and every session a test makes is this one process, so a home
 *  holds one. */
internal class PeerMachineSession(home: Path, val name: String, val id: String, sockets: Path) : AutoCloseable {
    private val pid = ProcessHandle.current().pid()
    private val folder = PeerSockets(sockets, null, System.getProperty("user.name"))
    private val socket: Path = folder.pathFor(pid).resolveSibling("$name-$pid.sock")
    private val inbox: ServerSocketChannel =
        assertInstanceOf(SocketBind.Bound::class.java, folder.bind(socket)).channel
    private val record: Path = Files.createDirectories(home.resolve(".claude/sessions")).resolve("$pid.json")

    init {
        Files.writeString(record, registration())
    }

    /** What the next message to arrive says, as the session reads it: the envelope and the text inside. A delivery
     *  that names its sender first asks this machine's seat daemon who answers to that name, which alone can take five
     *  seconds on a loaded machine, so the wait is [ARRIVAL_WAIT_SECONDS]. */
    suspend fun arrival(): String {
        val bytes = withTimeout(ARRIVAL_WAIT_SECONDS.seconds) {
            runInterruptible(Dispatchers.IO) { inbox.accept().use { Channels.newInputStream(it).readAllBytes() } }
        }
        val frame = Json.parseToJsonElement(bytes.decodeToString().trim().lines().last()).jsonObject
        return frame.getValue("message").jsonObject.getValue("content").jsonPrimitive.content
    }

    override fun close() {
        Files.deleteIfExists(record)
        inbox.close()
        Files.deleteIfExists(socket)
    }

    /** The registration as Claude Code writes one for an interactive session. */
    private fun registration(): String = buildJsonObject {
        put("pid", pid)
        put("sessionId", id)
        put("name", name)
        put("kind", "interactive")
        put("version", "2.1.310")
        put("peerProtocol", 1)
        put("messagingSocketPath", socket.toString())
    }.let(JsonObject::toString)
}

private const val ARRIVAL_WAIT_SECONDS = 30
