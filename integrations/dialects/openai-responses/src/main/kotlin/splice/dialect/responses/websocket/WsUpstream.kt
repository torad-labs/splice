// NEW: (ws-transport WS-1, 2026-07-31; moved out of :upstream 2026-08-01) the Responses
// WebSocket transport. It lives in the DIALECT because the Responses runner is its only caller:
// keeping it in the shared SPI exposed connection-lifecycle details no other module needs
// (review of #72). :daemon-head still sees only the WsRoundRunner seam, which is all the module
// law lets it see.
// The Responses WebSocket transport. The ChatGPT codex
// backend serves the Responses API over a v2 WebSocket (OpenAI-Beta: responses_websockets=…) whose
// payload frames are the SAME JSON events the SSE body carries — one event per text message — so a
// WS round yields the exact Flow<JsonObject> the stream translators already consume. What the WS
// adds over SSE is a REUSABLE connection: the server keeps the previous response's context per
// connection, which is what makes previous_response_id incremental turns possible (live spike
// receipt: .dev/research/spikes/responses-websocket.md).
//
// Laws (campaign ws-transport):
//   NEVER-BELOW-STATUS-QUO — every failure here (connect, busy, send, first-event timeout) surfaces
//   as `null`, and the caller falls back to the SSE full-send path. Only a tear AFTER the first
//   event follows the existing torn-stream rules (the flow throws; the translator's honest
//   terminal owns it), exactly like an SSE body tear today.
//   NO NEW DEPENDENCIES — java.net.http.WebSocket (JDK 21), same lineage as UpstreamClient's Java
//   engine. The dialect stays out of this file: the round-terminal predicate is INJECTED, so
//   :upstream never learns Responses event names.
//
// Decomposition campaign (HD-24): WsConnection, WsConnectionPool, WsConnectionFactory,
// WsRoundOpener, WsRoundStream, WsSeams, WsLogKeys, JdkWebSocketConnector and InboxListener all
// moved out of this file into siblings; every relocated member kept its name. This file is now the
// facade — construction and round() — plus the transport's own budgets.
package splice.dialect.responses.websocket

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import splice.core.util.Cancellables
import splice.core.util.ERR_SNIPPET
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.core.util.MonoClock

/**
 * The WebSocket upstream: every conversation's sockets, with no cap, plus the one operation the head
 * needs — [round]: send ONE request frame, get the round's events as a Flow, or `null` meaning
 * "use the SSE path for this round" (connect failed / connection busy / first event never came).
 *
 * Reuse contract: a connection is returned to the pool ONLY after a round ends at the injected
 * terminal predicate. A round that ends ANY other way (flow cancelled by the watchdog/client,
 * upstream tear, collector threw) kills the connection — leftover frames from a half-consumed
 * round must never bleed into the next one.
 */
public class WsUpstream(
    private val firstEventTimeoutMs: Long = FIRST_EVENT_TIMEOUT_MS,
    /** DR-182: the send half of the pre-commit window, which had no budget at all. */
    private val sendTimeoutMs: Long = SEND_TIMEOUT_MS,
    private val log: LogSink = LogSink {},
    /** Injectable socket factory — tests script a fake WebSocket without a live server. Receives
     *  the wss URI, the handshake headers, and the listener the socket must feed. */
    private val connector: WsConnector = JDK_CONNECTOR,
    /** The age past which an idle pooled connection is retired; see MAX_SOCKET_AGE_MS. The [defaults] knob
     *  wsMaxAgeMs sets it. */
    maxSocketAgeMs: Long = MAX_SOCKET_AGE_MS,
    /** Where socket ages are read; tests pass a clock they move. */
    clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
    /** How long a socket may sit idle before the background sweep closes it; the [defaults] knob wsIdleCloseMs. */
    idleCloseMs: Long = SOCKET_IDLE_CLOSE_MS,
) {

    private val logKeys = WsLogKeys()
    private val pool = WsConnectionPool(log, logKeys, connector, maxSocketAgeMs, idleCloseMs, clock)
    private val opener = WsRoundOpener(log, firstEventTimeoutMs, pool, sendTimeoutMs)
    private val stream = WsRoundStream(log, pool)

    /** The background sweep, held while a socket is open. A stopped head's transport opens no more, so once its last
     *  socket is closed nothing scheduled keeps the transport alive. */
    private var sweeping: AutoCloseable? = null
    private val sweepLock = Any()

    /** Where the background sweep is scheduled. A test in this module sets one that keeps the task, before the first
     *  round, so it can run the sweep after moving its clock. */
    internal var sweeps: WsSweeps = WsDaemonSweeps()

    /**
     * Run one request/response round over the key's WebSocket, for a caller that names no session.
     *
     * Returns `null` — meaning "this round rides SSE instead" — when the connection could not be
     * established, the frame could not be sent, or the first event did not
     * arrive within [firstEventTimeoutMs]. Once the first event HAS arrived, the returned flow is
     * committed: it replays that event and then relays the connection's inbox until [isTerminal]
     * matches (connection returns to the pool) or the stream tears (IOException out of the flow,
     * connection killed — the translator's honest-terminal path owns it from there).
     *
     * [frameFor] runs AFTER the connection is acquired so the chaining layer can pick
     * full-vs-incremental against the live connection's generation and return the frame to send.
     */
    public suspend fun round(
        key: String,
        headers: Map<String, String>,
        wssUrl: String,
        isTerminal: TerminalEvent,
        frameFor: RoundFrame,
    ): Flow<JsonObject>? = round(key, WsHandshake(wssUrl, headers), isTerminal, session = null, frameFor)

    /** The same round, with the client [session] it serves named on every socket log line. */
    internal suspend fun round(
        key: String,
        handshake: WsHandshake,
        isTerminal: TerminalEvent,
        session: String? = null,
        frameFor: RoundFrame,
    ): Flow<JsonObject>? {
        val conn = pool.acquire(key, session, handshake.headers, handshake.wssUrl) ?: return null
        keepSweeping()
        // Between winning the busy flag and handing back a flow there are two suspension points,
        // and a cancellation at either one used to propagate BEFORE any flow existed — so
        // onCompletion never ran, the busy flag stayed set, and every later round for this key lost
        // the CAS and rode SSE forever (review of #72). Any non-flow exit now poisons the
        // connection, which costs one reconnect instead of stranding the conversation.
        var handedOff = false
        return try {
            val frame = frameFor(conn)
            if (frame == null) {
                // Not sent, so the socket is as healthy as it was: back to the pool, not poisoned.
                handedOff = true
                pool.release(key, conn)
                return null
            }
            val first = if (opener.sendFrame(conn, key, frame)) opener.awaitFirstEvent(conn, key) else null
            first?.let { stream.roundFlow(conn, key, it, isTerminal) }?.also { handedOff = true }
        } finally {
            if (!handedOff) pool.failRound(conn, key)
        }
    }

    /** After the socket joined the pool: a sweep that just found the pool empty has either seen this socket or already
     *  let its schedule go, and this starts the next one. */
    private fun keepSweeping() {
        synchronized(sweepLock) {
            if (sweeping == null) sweeping = sweeps.every(SWEEP_PERIOD_MS, ::sweepOnce)
        }
    }

    private fun sweepOnce() {
        // A throw out of a scheduled task ends every later run, and nothing else closes an idle socket.
        Cancellables.runCatchingBestEffort(pool::sweep).onFailure {
            val why = "${it::class.simpleName}: ${it.message?.take(ERR_SNIPPET)}"
            log("[ws] warning: the idle sweep failed ($why); it runs again\n")
        }
        synchronized(sweepLock) {
            if (pool.openCount() == 0) {
                sweeping?.close()
                sweeping = null
            }
        }
    }
}

// The transport's budgets, at file scope because Kotlin main sources carry no `companion` blocks.
// Every one was already `private` inside that companion, so nothing gained reach.
private const val CONNECT_TIMEOUT_MS = 10_000L // same budget as UpstreamClient's TCP connect

// response.created is an immediate ack (probed live: arrives instantly even ahead of a
// long prefill), so a missing first event is a broken round, not a slow model.
private const val FIRST_EVENT_TIMEOUT_MS = 15_000L

// DR-182: the frame's delivery budget, and until now the one step of a round with no budget at
// all. Sized against the CONNECT budget rather than the first-event one: both bound a transport
// write on a live socket, where the only variable is bandwidth. A model's thinking time is NOT in
// this window; that is what FIRST_EVENT_TIMEOUT_MS covers, and it starts once this one is satisfied.
// This is the FLOOR: WsRoundOpener adds the frame's own transfer time on top (2026-09-02 — "~1.5 MB,
// the largest frame observed" was true when this was written and 7.7 MB frames are routine now).
private const val SEND_TIMEOUT_MS = 10_000L

// why: a socket past its idle or age limit lingers at most half a minute before the sweep closes it.
private const val SWEEP_PERIOD_MS = 30_000L
internal const val SOCKET_IDLE_CLOSE_MS = 600_000L // why: ten idle minutes, then the socket is closed

// OpenAI's websocket mode ends a connection at 60 minutes and answers the next request on it with
// websocket_connection_limit_reached (developers.openai.com/api/docs/guides/websocket-mode). Six
// rounds met that error between Oct 2 and Oct 4; each fell back to a full HTTP send. Sockets also
// drop with a 1006 before the limit. A drop on an idle socket costs only the reconnect the next round
// makes; a drop mid-round costs the round's elapsed time and an SSE re-run. Oct 3-6, the mid-round
// drops at 40-44 minutes of age all hit rounds that started on a socket already 38 to 44 minutes old.
// The age is checked when a round acquires an idle socket, which is retired past 35 minutes: no round
// starts on an older one, and each still has the full upstream timeout (Knob.UPSTREAM_TIMEOUT_MS, 900
// seconds) before the 60-minute limit. Each retirement costs one reconnect full-send.
internal const val MAX_SOCKET_AGE_MS = 2_100_000L

/** The real socket factory. */
private val JDK_CONNECTOR = WsConnector { uri, headers, listener ->
    JdkWebSocketConnector().jdkConnect(uri, headers, listener, CONNECT_TIMEOUT_MS)
}
