// The sending end of a peer message in these tests: a bound inbox socket, the receipts that come back to it, and the
// lines a session writes for Desktop.
package splice.desktop.acp

import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.sessions.note.PeerWire
import splice.sessions.peer.helper.HelperIdentity
import splice.sessions.peer.helper.PeerRegistryFiles
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.helper.SocketBind
import splice.sessions.peer.store.InboundFrame
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path

internal class BoundSocket(val channel: ServerSocketChannel, val socket: Path) : AutoCloseable {
    /** The next receipt sent here, on a connection of its own. */
    fun readReceipt(): InboundFrame.Receipt {
        channel.configureBlocking(false)
        Selector.open().use { selector ->
            channel.register(selector, SelectionKey.OP_ACCEPT)
            check(selector.select(5_000L) > 0) { "no receipt arrived" }
        }
        channel.configureBlocking(true)
        channel.accept().use { sender ->
            val buf = ByteBuffer.allocate(8192)
            val out = ByteArrayOutputStream()
            while (true) {
                buf.clear()
                val n = sender.read(buf)
                if (n <= 0) break
                out.write(buf.array(), 0, n)
            }
            return out.toString(Charsets.UTF_8).lines().filter(String::isNotBlank)
                .mapNotNull(PeerWire::decode).filterIsInstance<InboundFrame.Receipt>().single()
        }
    }

    override fun close() {
        channel.close()
        Files.deleteIfExists(socket)
    }
}

internal object PeerSocketFixture {
    /** [pid]'s inbox socket under [runtime], its key registered in [sessionsDir] when it has a [token]. */
    fun bind(runtime: Path, sessionsDir: Path, pid: Long, token: String?): BoundSocket {
        val uid = (Files.getAttribute(runtime, "unix:uid") as? Int)?.toLong()
        val sockets = PeerSockets(runtime, uid = uid, user = System.getProperty("user.name"))
        val path = sockets.pathFor(pid)
        val bound = when (val attempt = sockets.bind(path)) {
            is SocketBind.Bound -> attempt
            is SocketBind.Refused -> error("bind failed: ${attempt.reason}")
        }
        if (token != null) {
            PeerRegistryFiles(listOf(sessionsDir))
                .writeKey(sessionsDir, HelperIdentity(pid, null, null, 0L), path, token)
        }
        return BoundSocket(bound.channel, path)
    }

    /** A session's output, each line it writes sent to [received] as JSON. */
    fun lineSink(received: Channel<JsonObject>): OutputStream = object : OutputStream() {
        private val line = ByteArrayOutputStream()

        override fun write(b: Int) {
            if (b != '\n'.code) {
                line.write(b)
                return
            }
            received.trySend(Json.parseToJsonElement(line.toString(Charsets.UTF_8)).jsonObject)
            line.reset()
        }
    }
}
