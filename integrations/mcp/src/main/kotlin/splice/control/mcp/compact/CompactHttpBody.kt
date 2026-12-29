// What `/mcp/compact/{name}` takes of an upstream's answer off the wire: a plain body whole, an event stream only up to
// the event that answers the request, since a server may hold its stream open long after that.
package splice.control.mcp.compact

import kotlinx.serialization.json.JsonElement
import splice.control.mcp.CHILD_FRAME_MIB
import splice.mcp.harness.stdio.McpSseEvents
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow

// why: an HTTP server's one message is held to what a hosted server's one line is.
private const val COMPACT_MESSAGE_BYTES = CHILD_FRAME_MIB * 1024 * 1024

private const val LF: Byte = 10
private const val CR: Byte = 13

/** One response body: all of it, or of an event stream (when [events]) the one event that answers request [awaited],
 *  and nothing when the stream ends without it. */
internal class CompactHttpBody(
    private val events: Boolean,
    private val awaited: JsonElement?,
    private val wire: CompactHttpWire,
) : HttpResponse.BodySubscriber<String> {
    private val taken = CompletableFuture<String>()
    private val message = ByteArrayOutputStream()
    private var upstream: Flow.Subscription? = null
    private var lineEmpty = true
    private var afterCr = false

    override fun getBody(): CompletionStage<String> = taken

    override fun onSubscribe(subscription: Flow.Subscription) {
        upstream = subscription
        subscription.request(Long.MAX_VALUE)
    }

    override fun onNext(item: List<ByteBuffer>) {
        for (buffer in item) {
            while (buffer.hasRemaining() && !taken.isDone) take(buffer.get())
        }
    }

    override fun onError(throwable: Throwable) {
        taken.completeExceptionally(throwable)
    }

    override fun onComplete() {
        taken.complete(if (events) "" else message.toString(Charsets.UTF_8))
    }

    private fun take(byte: Byte) {
        if (message.size() >= COMPACT_MESSAGE_BYTES) {
            upstream?.cancel()
            taken.completeExceptionally(IOException("the upstream sent a message over $CHILD_FRAME_MIB MiB"))
            return
        }
        message.write(byte.toInt())
        if (events) followLines(byte)
    }

    /** An event ends at a blank line, and a line at LF, CR or both. */
    private fun followLines(byte: Byte) {
        val closesCrLf = byte == LF && afterCr
        val lineEnds = byte == LF || byte == CR
        afterCr = byte == CR
        if (closesCrLf) return
        if (lineEnds && lineEmpty) event()
        lineEmpty = lineEnds
    }

    private fun event() {
        val text = message.toString(Charsets.UTF_8)
        message.reset()
        val data = McpSseEvents(text.reader().buffered()).next()?.data
        val answers = awaited?.let { id -> data?.let { wire.answers(it, id) } } == true
        if (answers) {
            upstream?.cancel()
            taken.complete(text)
        }
    }
}
