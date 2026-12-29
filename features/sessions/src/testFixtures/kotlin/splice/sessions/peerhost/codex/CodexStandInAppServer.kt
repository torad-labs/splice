// A Codex app-server as a codex peer meets it: a WebSocket on the Codex home's control socket that answers initialize,
// reads one loaded thread, takes a turn/start, then reports the thread busy and, when the test says so, closed.
package splice.sessions.peerhost.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** [status] is the thread's status type thread/read reports: `notLoaded` for a thread this app-server does not hold. */
class CodexStandInAppServer(
    socket: Path,
    private val thread: String,
    private val status: String = "idle",
    /** What the server does on the open WebSocket before it reads the first request. */
    private val beforeReading: CodexStandInAppServer.(OutputStream) -> Unit = {},
) : AutoCloseable {
    /** The params of the turn/start the peer sent. */
    val turnStart = CompletableFuture<JsonObject>()

    /** Completed by the test once it has seen what it waits for: the server then reports the thread closed. */
    val closeThread = CompletableFuture<Unit>()

    private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)

    init {
        Files.createDirectories(socket.parent)
        server.bind(UnixDomainSocketAddress.of(socket))
        // A plain thread, not the common pool: the test JVM may run that pool with no workers.
        Thread { serve() }.apply { isDaemon = true }.start()
    }

    override fun close() {
        server.close()
    }

    private fun serve() {
        server.accept().use { channel ->
            val input = DataInputStream(Channels.newInputStream(channel).buffered())
            val output = Channels.newOutputStream(channel)
            upgrade(input, output)
            beforeReading(output)
            var message = read(input)
            while (message != null) {
                answer(Json.parseToJsonElement(message).jsonObject, output)
                message = read(input)
            }
        }
    }

    private fun answer(message: JsonObject, output: OutputStream) {
        val id = message["id"]?.toString()
        val reply = { result: String -> send(output, """{"jsonrpc":"2.0","id":$id,"result":$result}""") }
        val tell = { method: String, params: String -> send(output, """{"method":"$method","params":$params}""") }
        when (message["method"]?.toString()?.trim('"')) {
            "initialize" -> reply("{}")
            "thread/read" -> reply("""{"thread":{"id":"$thread","status":{"type":"$status"},"turns":[]}}""")
            "turn/start" -> {
                turnStart.complete(message["params"]?.jsonObject)
                reply("""{"turn":{"id":"turn-1","status":"inProgress","items":[]}}""")
                tell("thread/status/changed", """{"threadId":"$thread","status":{"type":"active","activeFlags":[]}}""")
                closeThread.get(WAIT_S, TimeUnit.SECONDS)
                tell("thread/closed", """{"threadId":"$thread"}""")
            }
            else -> Unit
        }
    }

    private fun upgrade(input: DataInputStream, output: OutputStream) {
        val request = ByteArrayOutputStream()
        while (!request.toString(Charsets.US_ASCII).endsWith("\r\n\r\n")) {
            val byte = input.read()
            check(byte >= 0) { "the client hung up inside its upgrade request" }
            check(request.size() < MAX_REQUEST_BYTES) { "the client's upgrade request passed 16 KiB" }
            request.write(byte)
        }
        val key = request.toString(Charsets.US_ASCII).lines()
            .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII)),
        )
        val answer = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(answer.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    /** One masked client text frame's text; null once the client closed or hung up. */
    private fun read(input: DataInputStream): String? {
        val first = input.read()
        if (first < 0) return null
        val second = input.readUnsignedByte()
        val length = when (val short = second and LENGTH_MASK) {
            SHORT_LENGTH -> input.readUnsignedShort()
            LONG_LENGTH -> input.readLong().toInt()
            else -> short
        }
        val mask = ByteArray(MASK_BYTES).also(input::readFully)
        val payload = ByteArray(length).also(input::readFully)
        val text = ByteArray(length) { (payload[it].toInt() xor mask[it % mask.size].toInt()).toByte() }
        return if (first and OPCODE_MASK == CLOSE_FRAME) null else text.toString(Charsets.UTF_8)
    }

    /** Sends [text] as one text frame. */
    fun send(output: OutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val head = when {
            bytes.size < SHORT_LENGTH -> byteArrayOf(TEXT_FRAME.toByte(), bytes.size.toByte())
            else -> byteArrayOf(
                TEXT_FRAME.toByte(),
                SHORT_LENGTH.toByte(),
                (bytes.size shr Byte.SIZE_BITS).toByte(),
                bytes.size.toByte(),
            )
        }
        output.write(head + bytes)
        output.flush()
    }
}

private const val LENGTH_MASK = 0x7F
private const val SHORT_LENGTH = 126
private const val LONG_LENGTH = 127
private const val MASK_BYTES = 4
private const val OPCODE_MASK = 0x0F
private const val CLOSE_FRAME = 0x8
private const val TEXT_FRAME = 0x81

// why: the client's upgrade request is under 200 bytes; the client itself allows the answer 16 KiB.
private const val MAX_REQUEST_BYTES = 16_384

private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

// why: a deadline for the test's own steps, long enough for a loaded machine.
const val WAIT_S = 30L
