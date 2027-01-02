// NEW: any-harness. The answer to a Chat Completions request. The gateway's turn answers its call in Messages: a
// stream of events, one whole message, or an error with its status. ChatReplyCall is that call with one difference:
// what is answered into it is said in Chat Completions (ChatReplyContent) on its way to the client. So the turn that
// runs is the one every caller of the gateway gets, with nothing of its own to know about this client's language, and
// every refusal it makes, from admission to a failure mid-answer, reaches the client in the shape it reads.
//
// The status, the headers and the moment of each write stay the turn's: a chunk is written when its event is, a
// keepalive when the turn pings, and an answer that breaks ends where it broke.
package splice.desktop.chat

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.util.reflect.TypeInfo
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import java.io.ByteArrayOutputStream
import java.io.IOException

/** [asking], with every answer made into it said in Chat Completions for the request [asked]. */
internal class ChatReplyCall(
    private val asking: ApplicationCall,
    private val asked: ChatAsked.Turn,
    private val created: Long,
) : ApplicationCall by asking {
    override suspend fun respond(message: Any?, typeInfo: TypeInfo?) {
        val answer = message as? OutgoingContent
        val kind = answer?.contentType
        val read = listOf(ContentType.Text.EventStream, ContentType.Application.Json).any { kind?.match(it) == true }
        if (answer == null || !read) return asking.respond(message, typeInfo)
        asking.respond(ChatReplyContent(answer, asking, asked, created), typeInfo)
    }
}

/** [answer], a Messages answer of the gateway's, as the Chat Completions answer the client is sent. */
internal class ChatReplyContent(
    private val answer: OutgoingContent,
    private val asking: ApplicationCall,
    private val asked: ChatAsked.Turn,
    private val created: Long,
) : OutgoingContent.WriteChannelContent() {
    private val json = SpliceJson.ignoreUnknown
    private val streamed = answer.contentType?.match(ContentType.Text.EventStream) == true

    override val status: HttpStatusCode? get() = answer.status

    override val contentType: ContentType =
        if (streamed) ContentType.Text.EventStream else ContentType.Application.Json

    // The body's length and type are this content's own; every other header the turn set goes on.
    override val headers: Headers
        get() = Headers.build {
            answer.headers.forEach { name, values ->
                if (!name.equals(HttpHeaders.ContentLength, true) && !name.equals(HttpHeaders.ContentType, true)) {
                    appendAll(name, values)
                }
            }
        }

    override suspend fun writeTo(channel: ByteWriteChannel) {
        try {
            coroutineScope {
                val from = source(this)
                var finished = false
                try {
                    if (streamed) stream(from, channel) else whole(from, channel)
                    finished = true
                } finally {
                    // The client is gone or the write failed: the turn's own writer must learn it as it would have
                    // from the client's socket, by its next write failing.
                    if (!finished) from.cancel(IOException("the Chat Completions client's stream closed"))
                }
            }
        } finally {
            channel.flushAndClose()
        }
    }

    /** The bytes [answer] writes, whichever way it writes them. A body that writes to a channel writes to one of
     *  this content's own, beside the read of it. */
    private fun source(scope: CoroutineScope): ByteReadChannel = when (answer) {
        is ByteArrayContent -> ByteReadChannel(answer.bytes())
        is ReadChannelContent -> answer.readFrom()
        is WriteChannelContent -> ByteChannel(autoFlush = true).also { pipe ->
            scope.launch {
                try {
                    answer.writeTo(pipe)
                } finally {
                    pipe.close()
                }
            }
        }
        is NoContent, is ProtocolUpgrade, is ContentWrapper -> ByteReadChannel.Empty
    }

    private suspend fun stream(from: ByteReadChannel, to: ByteWriteChannel) {
        val chunks = ChatChunks(asked.model, asked.usage, created)
        val lines = SseLines()
        val data = StringBuilder()
        val buffer = ByteArray(REPLY_READ_BYTES)
        while (true) {
            val count = from.readAvailable(buffer)
            if (count < 0) break
            lines.take(buffer, count).forEach { line ->
                when {
                    line.startsWith(REPLY_DATA_FIELD) -> data.append(line.removePrefix(REPLY_DATA_FIELD).trimStart())
                    line.isEmpty() && data.isNotEmpty() -> {
                        said(chunks, data.toString(), to)
                        data.clear()
                    }
                }
            }
        }
    }

    /** One event's [data], written as what it is worth: its chunks, or a comment line for a ping, which keeps the
     *  connection in use the way the turn meant and which every SSE reader passes over. */
    private suspend fun said(chunks: ChatChunks, data: String, to: ByteWriteChannel) {
        val event = JsonScalars.objectOrNull(json, data) ?: return
        val ping = JsonScalars.str(event, "type") == MessagesEvent.PING.wire
        val quiet = ping && !chunks.ended
        val frames = if (quiet) listOf(KEEPALIVE) else chunks.of(event).map { "$REPLY_DATA_FIELD $it\n\n" }
        if (frames.isEmpty()) return
        frames.forEach { to.writeFully(it.encodeToByteArray()) }
        to.flush()
    }

    private suspend fun whole(from: ByteReadChannel, to: ByteWriteChannel) {
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(REPLY_READ_BYTES)
        while (true) {
            val count = from.readAvailable(buffer)
            if (count < 0) break
            body.write(buffer, 0, count)
        }
        val text = body.toByteArray().decodeToString()
        val answered = JsonScalars.objectOrNull(json, text)
        val said = answered?.let { ChatErrors().refused(statusNow(), it) ?: completion(it) } ?: text
        to.writeFully(said.encodeToByteArray())
    }

    private fun completion(answered: JsonObject): String? = ChatCompletion(asked.model, created).of(answered)

    private fun statusNow(): Int = (answer.status ?: asking.response.status())?.value ?: HttpStatus.OK
}

/** The lines of a stream of bytes, as they complete. */
internal class SseLines {
    private val pending = ByteArrayOutputStream()

    /** The lines the first [count] bytes of [bytes] complete, each without its line end. */
    fun take(bytes: ByteArray, count: Int): List<String> {
        val lines = ArrayList<String>()
        for (at in 0 until count) {
            val byte = bytes[at]
            if (byte == REPLY_LINE_END) {
                lines += pending.toByteArray().decodeToString().removeSuffix("\r")
                pending.reset()
            } else {
                pending.write(byte.toInt())
            }
        }
        return lines
    }
}

private const val REPLY_DATA_FIELD = "data:"
private const val KEEPALIVE = ": keepalive\n\n"
private const val REPLY_LINE_END: Byte = 10

// why: one read of the turn's answer; an event is a few hundred bytes and a whole answer is read in a handful.
private const val REPLY_READ_BYTES = 8192
