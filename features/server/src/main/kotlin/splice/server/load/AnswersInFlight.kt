// NEW: server mode (#791, `[server] drain_seconds`). What a stop's drain waits for before it closes the listener: every
// request the listener has read whose answer is not yet all written to its client's connection.
//
// A relay is done when it has handed its answer to the engine, and the engine writes that answer a moment later, on
// the connection's event loop. Closing the listener shuts those loops down, and a loop that is shutting down closes
// every connection it holds before it runs what is queued on it, so a drain that waited for the turns alone could close
// the last turn's connection with its answer still queued: its client read a closed connection and no answer (CI on
// main, Nov 24, 2026: "HTTP/1.1 header parser received no bytes"). Counted at the connection instead, an answer ends
// when the last part of it is on the socket, or when its connection closes.
//
// It is also where a turn's place under the caps (ServerLoad, PersonLimits) is given back in time for its client's next
// turn. Given back only after the relay returned, the place could still be held when a client on a fast link had the
// whole answer and asked again, and that next turn was refused as full though its client never ran two at once. The
// connection gives it back as the answer's last part is handed to the socket, just before it is written: the relay
// has read its upstream to the end by then, so the upstream call the place counts is over, and the client cannot yet
// have the whole answer.
// The same moment marks the turn answered (LedgerTurn.answered): the client's next turn waits for this one's row, so it
// finds this one counted against its budget and its tokens a minute.
package splice.server.load

import io.ktor.server.application.ApplicationCall
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.util.AttributeKey
import io.netty.channel.Channel
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelPipeline
import io.netty.channel.ChannelPromise
import io.netty.channel.group.DefaultChannelGroup
import io.netty.handler.codec.http.HttpRequest
import io.netty.handler.codec.http.LastHttpContent
import io.netty.util.concurrent.GlobalEventExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicReference

internal class AnswersInFlight {
    // The listener's answers begun and not yet written, on every connection together.
    private val open = MutableStateFlow(0)

    // Every accepted connection on this listener, auto-removed when closed; used to drop idle keep-alive sockets on
    // socket-activated handover so clients reconnect onto the next daemon.
    private val connections = DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true)

    @Volatile
    private var leaving = false

    /** Counts the answers on the connection [pipeline] carries; the listener installs it on every connection. */
    fun watch(pipeline: ChannelPipeline) {
        val connection = Connection()
        // Ktor writes from http1; observe its raw input and output before it, and bind its public call after it.
        pipeline.addBefore(KTOR_HTTP1_HANDLER, WATCH_HANDLER, connection)
        pipeline.addAfter(KTOR_HTTP1_HANDLER, CALL_HANDLER, BindCall(connection))
        val _ = connections.add(pipeline.channel())
    }

    /** Closes completed idle keep-alives. A fresh accepted socket may not have read its first request yet;
     *  it can answer that request and then close after the final write. */
    fun closeIdleConnections() {
        leaving = true
        connections.forEach(::closeIfIdle)
    }

    private fun closeIfIdle(channel: Channel) {
        channel.eventLoop().execute {
            val connection = channel.pipeline().get(WATCH_HANDLER) as? Connection
            if (connection != null && connection.isAnsweredIdle()) channel.close()
        }
    }

    /** The write of [call]'s own answer. */
    fun delivery(call: ApplicationCall): Answer? = call.attributes.getOrNull(answerKey)

    /** Gives [places] back as the last write of [call]'s answer begins, before the client can ask again. */
    fun frees(call: ApplicationCall, places: OccupiedPlaces) {
        delivery(call)?.frees(places)
    }

    /** Waits up to [withinMs] for every answer begun to be written. Answers whether they all were. */
    suspend fun written(withinMs: Long): Boolean = withTimeoutOrNull(withinMs) { open.first { it == 0 } } != null

    /** How many answers are begun and not yet written now. */
    fun unwritten(): Int = open.value

    /** The final write's result is set before any of its listeners can close the connection. */
    internal class Answer {
        var bound = false
        private val held = AtomicReference<OccupiedPlaces?>()

        @Volatile
        private var lastWrite: ChannelFuture? = null

        val delivered: Boolean get() = lastWrite?.isSuccess == true

        /** [places] are given back as this answer's last part goes out, or now if it already has. */
        fun frees(places: OccupiedPlaces) {
            held.set(places)
            if (lastWrite != null) held.getAndSet(null)?.release()
        }

        fun ending(write: ChannelFuture) {
            lastWrite = write
            held.getAndSet(null)?.release()
        }
    }

    /** One connection's answers. Netty calls each of these on the connection's own event loop, one at a time. */
    private inner class Connection : ChannelDuplexHandler() {
        // The requests read on this connection whose answer's last part is not yet being written, oldest first:
        // HTTP/1.1 answers them in the order they were asked.
        private val unanswered = ConcurrentLinkedDeque<Answer>()

        // On this event loop only: dequeued answers still writing their last bytes are not idle.
        private var writing = 0
        private var answered = false

        /** Ktor emits calls in request order, even when application work on them runs concurrently. */
        fun bind(call: NettyApplicationCall) {
            val answer = unanswered.firstOrNull { !it.bound } ?: return
            answer.bound = true
            call.attributes.put(answerKey, answer)
        }

        fun isAnsweredIdle(): Boolean = answered && unanswered.isEmpty() && writing == 0

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (msg is HttpRequest) {
                unanswered.addLast(Answer())
                open.update { it + 1 }
            }
            ctx.fireChannelRead(msg)
        }

        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            val answer = if (msg is LastHttpContent) unanswered.pollFirst() else null
            if (answer == null) {
                ctx.write(msg, promise)
                return
            }
            // Written or failed, this answer is no longer the drain's to wait for.
            val done = promise.unvoid()
            answer.ending(done)
            writing++
            done.addListener {
                writing--
                answered = true
                open.update { it - 1 }
                if (leaving && isAnsweredIdle()) ctx.close()
            }
            ctx.write(msg, done)
        }

        override fun channelInactive(ctx: ChannelHandlerContext) {
            // A closed connection owes no answer it had not begun to write. Its turns' places are given back by their
            // relays, which see the connection close (WatchedRelay).
            val owed = unanswered.size
            unanswered.clear()
            open.update { it - owed }
            ctx.fireChannelInactive()
        }
    }

    private class BindCall(private val connection: Connection) : ChannelInboundHandlerAdapter() {
        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (msg is NettyApplicationCall) connection.bind(msg)
            ctx.fireChannelRead(msg)
        }
    }
}

// The name Ktor's Netty engine gives its HTTP/1.1 handler (NettyChannelInitializer); the listener speaks HTTP/1.1 only.
private const val KTOR_HTTP1_HANDLER = "http1"

private const val WATCH_HANDLER = "splice-answers-in-flight"
private const val CALL_HANDLER = "splice-answer-call"

private val answerKey = AttributeKey<AnswersInFlight.Answer>("splice-answer-delivery")
