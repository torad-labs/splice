// NEW: gateway Responses. The answer to a relayed Responses request is the upstream's own answer, handed to the client
// byte for byte: the events, their order and their fields are the upstream's, and the client that asked is one that
// reads them (Codex will not take text before `response.output_item.added`, nor an ending without its token total).
// Nothing is written that the upstream did not write, so a stream that breaks ends where it broke and the client
// reads it as a stream that broke. Splice reads the answer as it passes for one thing: how the response ended and
// what it cost, which a stream says in its last event.
//
// A request that asks for no stream (`stream` false or absent, OpenAI's default) is answered by an upstream that takes
// one with the whole response as one JSON body. The upstream says which it sent in its content type, and the client
// is told the same: a JSON body goes on as JSON, and is read whole for its `status` and `usage` once its last byte
// has passed.
package splice.head.relay

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import splice.core.json.SpliceJson
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.http.SseChannelBody
import splice.upstream.RelayedEnd
import splice.upstream.ResponsesRelay
import splice.upstream.StreamRead
import splice.upstream.credentials.AccountSelection
import splice.upstream.transport.ChannelReads
import splice.upstream.transport.UpstreamResponse
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

/** One relayed request as it goes: who asked for what, the login it runs on, and what is known of its answer. */
internal class RelayRun(val model: String, val session: String?, val perf: TurnPerf) {
    /** The pooled login the request runs on; null on a provider with one login. */
    var account: AccountSelection? = null

    /** Whether any of the answer was handed to the client: from then on the request is never sent again. */
    @Volatile
    var started: Boolean = false

    /** How the upstream's stream said the response ended; null while it has not, and for a stream that never did. */
    @Volatile
    var ended: RelayedEnd? = null

    /** The upstream's stream broke after some of it reached the client. */
    @Volatile
    var torn: IOException? = null

    /** The client stopped taking the answer before the stream ended. */
    @Volatile
    var clientLeft: Boolean = false

    /** The outcome its Requests row carries, set once by whoever answered the client. */
    @Volatile
    var outcome: String? = null

    /** How an answer that was handed to the client went. One that said how the response ended is judged by that,
     *  whatever its client did after: a client may hang up the moment it has read the last event. One that never
     *  said is a client that stopped reading, or an answer that did not end well. */
    fun streamed(): OutcomeTag {
        val last = ended
        return when {
            last != null -> if (last.failed) OutcomeTag.UPSTREAM_FAILED else OutcomeTag.OK
            clientLeft -> OutcomeTag.CLIENT_ABORT
            else -> OutcomeTag.UPSTREAM_FAILED
        }
    }
}

/** The upstream's answer to the client, and the reading of how the response ended on the way. */
internal class ResponsesStreamPipe(private val relay: ResponsesRelay) {
    /** Answers [call] with [resp]'s body, as the kind of answer the upstream says it is. The first bytes are read
     *  before the answer begins, so one that breaks before any of it exists is told as torn with nothing sent and
     *  may be asked for again. */
    suspend fun pipe(call: ApplicationCall, resp: UpstreamResponse, run: RelayRun): StreamRead<Unit> {
        val upstream = resp.bodyChannel()
        val buffer = ByteArray(PIPE_BUFFER_BYTES)
        val first = try {
            ChannelReads.readAvailableOrEof(upstream, buffer)
        } catch (torn: IOException) {
            return StreamRead.Torn(torn)
        }
        if (first < 0) return StreamRead.Torn(EOFException("the answer's stream ended before its first byte"))
        resp.headerNames().filter(relay::returns).forEach { name ->
            resp.header(name)?.let { call.response.header(name, it) }
        }
        run.perf.markOnce(PerfKeys.FIRST_BYTE)
        run.started = true
        val said = resp.header(HttpHeaders.ContentType).orEmpty().trim()
        val whole = said.startsWith(WHOLE_ANSWER_TYPE, ignoreCase = true)
        val reading = if (whole) RelayedWhole(relay, run) else RelayedEvents(relay, run)
        val type = if (whole) ContentType.Application.Json else ContentType.Text.EventStream
        val copy = RelayCopy(upstream, reading, run)
        call.respond(RelayedAnswer(type) { client -> copy.to(client, buffer, first) })
        return StreamRead.Read(Unit)
    }
}

/** The answer's body as the client is sent it: the upstream's bytes under the content type the upstream gave them,
 *  closed clean in a finally as SseChannelResponse is, so a copy that ends by throwing does not cancel the channel
 *  over bytes the engine's reader has not taken yet. */
private class RelayedAnswer(
    override val contentType: ContentType,
    private val body: SseChannelBody,
) : OutgoingContent.WriteChannelContent() {
    override suspend fun writeTo(channel: ByteWriteChannel) {
        try {
            body(channel)
        } finally {
            channel.flushAndClose()
        }
    }
}

/** What reads a relayed answer's bytes as they pass, for how the response ended. */
internal interface RelayedReading {
    fun read(bytes: ByteArray, count: Int)

    /** The answer's last byte has passed. */
    fun finished() {}
}

/** The copy of one answer to its client, each chunk read for how the response ended as it passes. */
private class RelayCopy(
    private val upstream: ByteReadChannel,
    private val events: RelayedReading,
    private val run: RelayRun,
) {
    /** [buffer] holds the stream's first [first] bytes, and is the room every later read uses. */
    suspend fun to(client: ByteWriteChannel, buffer: ByteArray, first: Int) {
        var count = first
        while (count >= 0) {
            events.read(buffer, count)
            // A client that hung up fails the write as an IOException or, on a channel already closed, an
            // IllegalStateException: both end the copy, which hangs up on the upstream.
            val written = Cancellables.runCatchingCleanup {
                client.writeFully(buffer, 0, count)
                client.flush()
            }
            if (written.isFailure) {
                run.clientLeft = true
                return
            }
            count = try {
                ChannelReads.readAvailableOrEof(upstream, buffer)
            } catch (torn: IOException) {
                run.torn = torn
                return
            }
        }
        events.finished()
        run.perf.mark(PerfKeys.STREAM_END)
    }
}

/** The stream's events as its bytes pass: each `data:` line is read as the event it carries and asked whether it is
 *  the response's last. A line longer than [MAX_EVENT_BYTES] is passed on unread, as every line is. */
internal class RelayedEvents(private val relay: ResponsesRelay, private val run: RelayRun) : RelayedReading {
    private val line = ByteArrayOutputStream()
    private var oversized = false

    override fun read(bytes: ByteArray, count: Int) {
        var from = 0
        for (at in 0 until count) {
            if (bytes[at] != EVENT_LINE_END) continue
            keep(bytes, from, at - from)
            ended()
            from = at + 1
        }
        keep(bytes, from, count - from)
    }

    private fun keep(bytes: ByteArray, from: Int, length: Int) {
        if (oversized || length <= 0) return
        if (line.size() + length > MAX_EVENT_BYTES) {
            oversized = true
            line.reset()
            return
        }
        line.write(bytes, from, length)
    }

    private fun ended() {
        val text = if (oversized) "" else line.toString(Charsets.UTF_8).trimEnd('\r')
        line.reset()
        oversized = false
        if (!text.startsWith(EVENT_DATA_FIELD)) return
        val event = JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, text.removePrefix(EVENT_DATA_FIELD).trim())
        relay.ended(event ?: return)?.let { run.ended = it }
    }
}

/** A whole response as its bytes pass: kept until the last one, then read for its `status` and `usage`. A body longer
 *  than [MAX_EVENT_BYTES] is passed on unread, and its row then says the answer did not say how it ended. */
internal class RelayedWhole(private val relay: ResponsesRelay, private val run: RelayRun) : RelayedReading {
    private val body = ByteArrayOutputStream()
    private var oversized = false

    override fun read(bytes: ByteArray, count: Int) {
        if (oversized) return
        if (body.size() + count > MAX_EVENT_BYTES) {
            oversized = true
            body.reset()
            return
        }
        body.write(bytes, 0, count)
    }

    override fun finished() {
        if (oversized) return
        val response = JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, body.toString(Charsets.UTF_8))
        relay.answered(response ?: return)?.let { run.ended = it }
    }
}

private const val PIPE_BUFFER_BYTES = 16 * 1024
private const val WHOLE_ANSWER_TYPE = "application/json"
private const val MAX_EVENT_BYTES = 8 * 1024 * 1024
private const val EVENT_LINE_END = '\n'.code.toByte()
private const val EVENT_DATA_FIELD = "data:"
