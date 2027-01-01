// NEW: kt-no-exception-as-outcome (2026-10-09) — how one SSE attempt's read ENDED EARLY, as a value.
//
// A tear before the client saw a frame, and a frame over our size limit, used to be thrown out of the event flow the
// translator collects, so every translator carried a catch list that knew to rethrow them. The flow ends instead:
// [TearAwareEvents] records the fact here and completes, the translator sees an ordinary end of stream, and
// [SseRoundConsume] reads the fact after the translator returns. Everything the translator was handed before the end
// has been delivered by then, so no frame is held back or written late. What a translator writes on a flow that ended
// with no terminal is its closing: it flushes the tool calls it was holding and closes its blocks. [gate] keeps every
// such write off a client whose turn ends on the recorded ending, so a tear before any client-visible content leaves
// nothing shown and the attempt stays recoverable (a flushed half-built tool call is content, and blocks the reissue).
// The websocket path takes the same shape for its re-serve (SseReserve).
package splice.head.transport

import splice.upstream.StreamRead
import splice.upstream.sse.WireSink
import splice.upstream.transport.SseFrameTooLarge
import java.io.IOException

/** Per attempt: SseRoundConsume makes one for each stream it reads, because a re-issued request is a new attempt.
 *  It holds when the attempt's request was posted and, once the stream stops early, how it ended. */
internal class RoundEnd(val postedAtMs: Long? = null, val stamps: StampWatch? = null) : AttemptEnd {
    @Volatile
    var torn: IOException? = null

    @Volatile
    var oversized: SseFrameTooLarge? = null

    override val over: Boolean get() = torn != null || oversized != null || stamps?.withheld != null

    /** The sink the translator writes to: what it writes on a flow that ended early must not reach a client whose turn
     *  ends on the recorded ending instead. */
    fun gate(inner: WireSink): WireSink = EndGatedSink(inner, this)

    /** How the attempt's stream ended early, or null when it ran to its end and the translator's outcome stands. */
    fun early(): StreamRead<Nothing>? =
        torn?.let { StreamRead.Torn(it) } ?: oversized?.let { StreamRead.Oversized(it) }
}
