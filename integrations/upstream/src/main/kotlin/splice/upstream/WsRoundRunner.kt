// NEW: (ws-transport WS-3, 2026-08-01) the WS seam the generic head drives — and ONLY the seam.
// The concrete transport (WsUpstream/WsConnection) deliberately does NOT live here: it is used by
// exactly one caller, the Responses dialect, and keeping an implementation type in :upstream
// widened the shared surface for no consumer (review of #72). :daemon-head needs the interface and the
// sentinel, nothing more, and the module law gives it nothing more.
package splice.upstream

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import splice.core.auth.Credentials
import splice.core.perf.TurnPerf
import splice.core.turn.TurnMeta

/**
 * The WS seam the generic head drives (ws-transport WS-3). It lives in :upstream because the
 * module law forbids :daemon-head from naming a dialect type (splice.module-law.gradle.kts:15-31), so
 * every Responses-specific decision — the round-terminal vocabulary, the chaining frame, the
 * pre-content failure test — is supplied by the provider behind this interface.
 *
 * Contract: [attempt] returns null for "serve this round over SSE", which is the answer to every
 * failure (NEVER-BELOW-STATUS-QUO). The head then runs its normal upstream POST, and SSE keeps
 * sole ownership of retry, the single-flight 401 refresh and the shared 429 cooldown (L5).
 */
public interface WsRoundRunner {

    /** Attempt one round; null = ride SSE. [turnHeaders] are the PER-TURN headers the SSE path
     *  would send — they participate in connection identity, because a WebSocket's handshake
     *  headers are fixed for the socket's life and a turn needing a different set must not reuse
     *  a socket opened without it (adversarial review of WS-3: a lite marker was silently dropped). */
    public suspend fun attempt(
        bodyJson: String,
        meta: TurnMeta,
        turnHeaders: Map<String, String>,
        creds: Credentials,
    ): WsRound?

    /** The optional timing seam preserves existing runners; unobserved transport milestones stay absent. */
    public suspend fun attempt(
        bodyJson: String,
        meta: TurnMeta,
        turnHeaders: Map<String, String>,
        creds: Credentials,
        perf: TurnPerf?,
    ): WsRound? {
        perf?.upstream?.begin()
        return attempt(bodyJson, meta, turnHeaders, creds)
    }

    /** True when [event] ends the round in FAILURE. The head uses this to bail to SSE while the
     *  client has still seen nothing, so an upstream error keeps SSE's retry/refresh/cooldown
     *  rather than being served raw over the WebSocket. */
    public fun isFailureTerminal(event: JsonObject): Boolean

    /** True when [event] is a failure of the SOCKET rather than of the request, so the same request can succeed on a
     *  new socket. The head then sends the round again at once on a fresh socket of the same login, with no backoff,
     *  before any HTTP fallback (2026-10-27). False for every event by default. */
    public fun isSocketFault(event: JsonObject): Boolean = false

    /** True when [event] is the provider closing the socket at its planned lifetime, not a failure of the request or
     *  of the answer: a round it closes mid-answer is continued on a fresh socket on the rotations' own count, with no
     *  line to the person and no failure's budget spent (2026-11-08). False for every event by default. */
    public fun isPlannedClose(event: JsonObject): Boolean = false

    /** Called once the round is over: [ok] true only for a clean, fully-consumed terminal.
     *  Anything else must clear the chaining state — a response id that was never completed would
     *  anchor the next turn onto context the server never finished building. */
    public fun roundEnded(meta: TurnMeta, ok: Boolean)

    /** The head served this round WITHOUT the overlay (no credentials, transport declined, or a
     *  pre-content failure fell back). The conversation still advanced, so any chaining state must
     *  be dropped — a chain anchored before a turn the server never saw would make the next delta
     *  omit that turn entirely. */
    public fun roundBypassed(meta: TurnMeta)
}

/**
 * A runner that reads the request tree the head holds, so the tree reaches the socket without being rendered to
 * text and parsed back into another tree. It answers exactly as [WsRoundRunner.attempt] does for that tree's text.
 *
 * It is a separate type and never a default overload on [WsRoundRunner], for the reason [RoundBodyPost] is: `by`
 * delegation would forward a default to the delegate and skip a wrapper that overrides the text form.
 */
public interface WsRequestRunner {
    public suspend fun attempt(
        request: JsonObject,
        meta: TurnMeta,
        turnHeaders: Map<String, String>,
        creds: Credentials,
        perf: TurnPerf?,
    ): WsRound?
}

/**
 * One accepted round: its events, and the one operation the head needs on it besides collecting.
 *
 * [abort] tears down THIS round's event source so a stalled round can be reaped without taking the
 * turn down with it (DR-7). It must make [events] fail with an **IOException**, not cancel a
 * coroutine: a torn read is something every stream translator already folds into an honest
 * terminal, so the round's partial survives and the fold loop can continue from it, whereas
 * cancelling the collector takes the translator down with the round and the salvage dies with it.
 * The SSE path reaps exactly this way, by cancelling the response body.
 *
 * WHY THE ABORT RIDES THE ROUND instead of being a method keyed by [TurnMeta], which is what this
 * seam was first widened to: the head has no name for a round that is precise enough. The chaining
 * identity is (session, conversation), but a CONNECTION is identified by that plus the model and a
 * digest of the per-turn headers — deliberately, since a compact turn needs a socket opened without
 * the lite marker — so one conversation can legitimately hold two live rounds on two sockets, and a
 * registry keyed by chain would abort the wrong one (grok-splice, before it shipped). The head
 * cannot recompute the connection key either; the headers are not on the meta. Closing over the
 * round removes the identity question rather than answering it, which is also exactly what the SSE
 * path does with its response body.
 *
 * It may fire LATE, after the round has ended, because the signal and the round's own completion
 * race by construction. An implementation must make that a no-op — see the lease check in the
 * Responses runner for why "has this round finished" is not the same question as "is this
 * connection idle".
 */
public data class WsRound(
    public val events: Flow<JsonObject>,
    public val abort: WsRoundAbort,
    /** The round's socket-level liveness, read by the idle watchdog (2026-09-06). The backend pings
     *  every ~20 s on a healthy path whether or not the model has anything to say, so "no frame for
     *  300 s, last ping 8 s ago" is a model still reasoning and "no frame for 300 s, no ping for
     *  90 s" is a dead path. Default: never pinged, which is the SSE path's answer too — the tiers
     *  then judge exactly as before. */
    public val pathPulse: WsPathPulse = WsPathPulse { NEVER_PINGED_MS },
)

/** [WsRound.pathPulse]'s one reading: milliseconds since the server's last ping frame on this
 *  round's socket, [NEVER_PINGED_MS] when there has been none. An interface rather than a function
 *  type (kt-no-lambda-seam). */
public fun interface WsPathPulse {
    public fun lastPingAgoMs(): Long
}

/** The pulse of a socket that has never been pinged, and of a transport that has no pings (SSE). */
public const val NEVER_PINGED_MS: Long = Long.MAX_VALUE

/** [WsRound.abort]'s one operation, as an interface rather than a function type (kt-no-lambda-seam). */
public fun interface WsRoundAbort {
    public fun abort()
}
