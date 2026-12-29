// PORT-OF: WsUpstream.kt @ 81ff23c — invariants: kill() poisons via abort() not sendClose() (an
// abnormal end must never block behind a graceful handshake), and receiveCatching() returns inbox
// closure as a VALUE (see the method doc) so it can never escape past round()'s SSE-fallback null.
package splice.dialect.responses.websocket

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.serialization.json.JsonObject
import splice.core.util.Cancellables
import splice.core.util.LogSink
import java.net.http.WebSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One live upstream WebSocket + its inbox. [generation] is the chaining layer's reconnect
 *  detector: a new socket for the same key gets a new generation, and chaining state pinned to an
 *  older generation must full-send (the server's per-connection context died with the socket). */
public class WsConnection internal constructor(
    internal val socket: WebSocket,
    internal val inbox: Channel<JsonObject>,
    public val generation: Long,
    private val log: LogSink,
    /** Stamped by the listener (frames, pings) and the pool (round start/end); read on the close line. */
    internal val pulse: WsPulse,
    /** The key's digest and the client session, the form every log line about this socket names. */
    internal val label: String,
) {
    internal val busy = AtomicBoolean(false)
    internal val dead = AtomicBoolean(false)

    /** Which ROUND currently holds this connection. Bumped by every acquire, so a round can ask
     *  "is this still mine" and get an answer that survives pool reuse.
     *
     *  DR-7 needs that question and none of the existing flags answer it (grok-splice, before the
     *  wrong version shipped): [generation] identifies the SOCKET and does not change when the pool
     *  hands the same object to the next round, and [terminalSeen] is reset to false by that same
     *  acquire — so a late abort from a finished round would look at a REUSED connection, see "no
     *  terminal yet", and kill the round that had just taken it over. Gating on the lease closes
     *  that; the worst a stale abort can now do is kill an idle pooled connection, which costs one
     *  reconnect and is the status quo for every tear already. */
    internal val lease = AtomicLong(0)

    /** Held while the lease moves and while an abort reads it and closes the socket. Without it an abort of a finished
     *  round could read its own lease, pause while the next round took the connection, and close it under that round. */
    private val leaseLock = Any()

    /** Set by the consumer when the round's terminal event has been taken. From that moment ANY
     *  further frame is a late tail belonging to a finished round, and the listener (the producer)
     *  poisons the connection on arrival. The consumer-side `inbox.isEmpty` check is only a
     *  sample and cannot fence a frame that lands just after it (review of #72); this can, because
     *  it runs on the producer itself. */
    internal val terminalSeen = AtomicBoolean(false)

    /** A new round holds this connection: from here every abort of an earlier round is stale. */
    internal fun renewLease(): Long = synchronized(leaseLock) { lease.incrementAndGet() }

    /** Close the socket if the round that held [held] still holds it. */
    internal fun killIfHeld(held: Long): Unit = synchronized(leaseLock) { if (lease.get() == held) kill() }

    /** Poison this connection: no further rounds will reuse it; the socket is torn down hard.
     *  abort(), not sendClose() — the one caller path that lands here is an ABNORMAL end (tear,
     *  timeout, cancelled round, eviction), where a graceful close handshake could block behind
     *  the very stall being escaped. */
    internal fun kill() {
        if (dead.compareAndSet(false, true)) {
            Cancellables.runCatchingCancellable { socket.abort() }
                .onFailure { log("[ws] abort of a torn socket failed (already dead): ${it::class.simpleName}\n") }
            inbox.close()
        }
    }

    /** Receive one event, or null when the inbox is CLOSED.
     *
     *  Why this exists (adversarial review of WS-1, 2026-07-31): `receive()` signals closure by
     *  THROWING ClosedReceiveChannelException, which extends NoSuchElementException -> RuntimeException
     *  and is therefore outside runCatchingCancellable's {IOException, SerializationException,
     *  IllegalArgumentException} (core/util/Cancellables.kt). A server closing cleanly before
     *  answering threw straight out of round(), past withTimeoutOrNull, so the caller never received
     *  the `null` the whole SSE-fallback design depends on — a NEVER-BELOW-STATUS-QUO violation that
     *  surfaced as a client-visible error where SSE would have served the turn.
     *  receiveCatching() returns the closure as a VALUE, so it cannot escape. */
    internal suspend fun receiveCatching(): ChannelResult<JsonObject> = inbox.receiveCatching()
}
