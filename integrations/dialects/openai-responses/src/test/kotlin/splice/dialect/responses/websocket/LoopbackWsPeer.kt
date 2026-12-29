// NEW: a Responses websocket peer on 127.0.0.1, so a test drives the websocket runner over a real socket through the
// JDK's own client instead of a stand-in for java.net.http.WebSocket.
package splice.dialect.responses.websocket

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.auth.Credentials
import splice.core.perf.TurnPerf
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.MonoClock
import splice.dialect.responses.request.responsesRequestJson
import splice.upstream.WsRound
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val BACKLOG = 50

// RFC 6455: the handshake's fixed GUID (1.3), and the frame header's bits and opcodes (5.2).
private const val HANDSHAKE_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
private const val FIN = 0x80
private const val OPCODE_BITS = 0x0F
private const val LENGTH_BITS = 0x7F
private const val TEXT = 0x1
private const val CLOSE = 0x8
private const val SHORT_LENGTH = 126
private const val LONG_LENGTH = 127
private const val MASK_BYTES = 4
private const val BYTE_BITS = 8

/** What the peer answers one request with: each event as a text frame, then a close with [close] when it is set, or the
 *  connection's end with no close frame when it [drops]. */
internal data class PeerReply(val events: List<String>, val close: Int? = null, val drops: Boolean = false)

/** Answers the nth request it receives, over all its sockets, with [answer] of n. A socket stays open between rounds. */
internal class LoopbackWsPeer(private val answer: (Int) -> PeerReply) : AutoCloseable {
    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val threads = Executors.newVirtualThreadPerTaskExecutor()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val asked = AtomicInteger()

    val url: String = "ws://127.0.0.1:${server.localPort}/responses"

    /** Every request frame received, in arrival order. */
    val requests = CopyOnWriteArrayList<JsonObject>()

    /** Opens once the peer has dropped a connection. */
    val dropped = CountDownLatch(1)

    /** How many sockets the peer accepted. */
    val connections: Int get() = sockets.size

    private val accepting = threads.submit { untilClosed(::acceptAll) }

    override fun close() {
        server.close()
        accepting.get()
        sockets.forEach(Socket::close)
        threads.close()
    }

    private fun acceptAll() {
        while (true) {
            val socket = server.accept()
            sockets += socket
            threads.execute { untilClosed { serve(socket) } }
        }
    }

    /** Runs [work] until its socket closes, from either end. */
    private fun untilClosed(work: () -> Unit) {
        try {
            work()
        } catch (e: IOException) {
            HandledFailures.record("test.loopback_ws_peer", e)
        }
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = socket.getOutputStream()
        upgrade(input, output)
        var text = readMessage(input)
        while (text != null) {
            requests += responsesRequestJson.parseToJsonElement(text).jsonObject
            val reply = answer(asked.getAndIncrement())
            reply.events.forEach { writeFrame(output, TEXT, it.toByteArray()) }
            reply.close?.let { writeFrame(output, CLOSE, byteArrayOf((it shr BYTE_BITS).toByte(), it.toByte())) }
            if (reply.drops) {
                socket.close()
                dropped.countDown()
            }
            text = readMessage(input)
        }
    }

    private fun upgrade(input: DataInputStream, output: OutputStream) {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.readUnsignedByte().toChar())
        val key = head.lineSequence()
            .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
            .substringAfter(':')
            .trim()
        val digest = MessageDigest.getInstance("SHA-1").digest((key + HANDSHAKE_GUID).toByteArray())
        val accept = Base64.getEncoder().encodeToString(digest)
        val switching = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(switching.toByteArray())
        output.flush()
    }

    /** One whole message, or null when the client closed the socket. */
    private fun readMessage(input: DataInputStream): String? {
        val message = ByteArrayOutputStream()
        do {
            val head = input.readUnsignedByte()
            val length = payloadLength(input.readUnsignedByte() and LENGTH_BITS, input)
            val mask = input.readNBytes(MASK_BYTES)
            val payload = input.readNBytes(length)
            for (at in payload.indices) {
                payload[at] = (payload[at].toInt() xor mask[at % MASK_BYTES].toInt()).toByte()
            }
            if ((head and OPCODE_BITS) == CLOSE) return null
            message.writeBytes(payload)
        } while ((head and FIN) == 0)
        return message.toString(Charsets.UTF_8)
    }

    private fun payloadLength(short: Int, input: DataInputStream): Int = when (short) {
        SHORT_LENGTH -> input.readUnsignedShort()
        LONG_LENGTH -> input.readLong().toInt()
        else -> short
    }

    private fun writeFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val frame = ByteArrayOutputStream()
        frame.write(FIN or opcode)
        if (payload.size < SHORT_LENGTH) {
            frame.write(payload.size)
        } else {
            frame.write(SHORT_LENGTH)
            frame.write(payload.size shr BYTE_BITS)
            frame.write(payload.size)
        }
        frame.writeBytes(payload)
        output.write(frame.toByteArray())
        output.flush()
    }
}

/** The Responses websocket runner and its real transport in front of a [LoopbackWsPeer]. */
internal class LoopbackRig(
    session: ResponsesWsSession = ResponsesWsSession(),
    clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
    prefill: Boolean = false,
    answer: (Int) -> PeerReply,
) : AutoCloseable {
    val peer = LoopbackWsPeer(answer)
    val logs = CopyOnWriteArrayList<String>()
    val transport = WsUpstream(log = LogSink { logs += it }, clock = clock)
    val runner = ResponsesWsRunner(
        transport = transport,
        session = session,
        wssUrl = peer.url,
        handshakeHeaders = { emptyMap() },
        webSocketPrefill = prefill,
        log = LogSink { logs += it },
    )

    private val meta = TurnMeta(
        compact = false,
        reasoning = TurnReasoning(ReasoningDisplay.TEXT, effort = "high", summary = "detailed", budgetTokens = null),
        route = TurnRoute(
            stream = true,
            originalModel = "claude-codex--gpt-6.1-sol",
            upstreamModel = "gpt-6.1-sol",
            clientMaxTokens = null,
        ),
        scope = TurnScope(conversationKey = "loopback-conversation", sessionId = "loopback-session"),
    )

    /** One round of the rig's one conversation; null when the socket does not take it and HTTP would. */
    suspend fun attempt(body: String, perf: TurnPerf? = null): WsRound? =
        runner.attempt(body, meta, emptyMap(), Credentials.Bearer("synthetic", "synthetic"), perf)

    override fun close() = peer.close()
}
