// The desktop's thread stream patches a conversation, and a patch may name its value before its path. Only the thread's
// status is wanted: a long value of another path is passed over whichever comes first, and never ends the connection.
package splice.sessions.peerhost.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Path

class CodexIpcPatchOrderTest {
    @TempDir
    lateinit var dir: Path

    private val messagePath = """["turns",0,"text"]"""
    private val statusPath = """["threadRuntimeStatus","type"]"""
    private val idle = """{"value":"idle","path":$statusPath,"op":"replace"}"""

    private fun valueFirst(value: String, path: String): String =
        """{"value":$value,"path":$path,"op":"replace"}"""

    /** What the client reads from a desktop that sends each of [streams], a list of patches, as one frame. */
    private fun received(streams: List<List<String>>): List<JsonObject> {
        val address = UnixDomainSocketAddress.of(dir.resolve("ipc.sock"))
        return ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { listener ->
            listener.bind(address)
            Thread { listener.accept().use { desktop -> streams.forEach { send(desktop, it) } } }
                .apply { isDaemon = true }.start()
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            channel.connect(address)
            CodexIpcSocket(channel).use { socket ->
                streams.map { Json.parseToJsonElement(checkNotNull(socket.receive())).jsonObject }
            }
        }
    }

    private fun send(desktop: SocketChannel, patches: List<String>) {
        val payload = (
            """{"type":"broadcast","method":"thread-stream-state-changed","version":13,"params":{"change":""" +
                """{"type":"patches","baseRevision":1,"revision":2,"patches":[${patches.joinToString()}]}}}"""
            ).toByteArray()
        val frame = ByteBuffer.allocate(Int.SIZE_BYTES + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(payload.size).put(payload).flip()
        while (frame.hasRemaining()) desktop.write(frame)
    }

    /** The patches a frame came through with. */
    private fun kept(frame: JsonObject): List<String> =
        frame.getValue("params").jsonObject.getValue("change").jsonObject.getValue("patches").jsonArray
            .map { it.toString() }

    private val status = """{"op":"replace","path":["threadRuntimeStatus","type"],"value":"idle"}"""

    @Test
    fun `a long value named before another path is passed over and the status after it is read`() {
        val long = JsonPrimitive("a \"quoted\" part ✓ and a \\ backslash ".repeat(1_000)).toString()
        val typed = """{"type":$long,"text":$long}"""
        val patches = listOf(valueFirst(long, messagePath), valueFirst(typed, """["turns",1]"""), idle)
        assertEquals(listOf(status), kept(received(listOf(patches)).single()))
    }

    @Test
    fun `a status is read wherever in the frame it falls`() {
        val lengths = (3_900..4_300 step 3) + (7_900..8_400 step 3)
        val frames = received(lengths.map { listOf(valueFirst("\"${"x".repeat(it)}\"", messagePath), idle, idle) })
        assertEquals(lengths.map { listOf(status, status) }, frames.map(::kept))
    }

    @Test
    fun `a status longer than any status is still an unreadable stream`() {
        val long = "\"${"x".repeat(32_768)}\""
        val failure = assertThrows(IOException::class.java) { received(listOf(listOf(valueFirst(long, statusPath)))) }
        assertEquals("the desktop IPC frame could not be projected", failure.message)
    }
}
