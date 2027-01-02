// NEW: the harness's port (docs/specs/harness.md, decision 11). What the turn asks of whatever works beside it before a
// request goes upstream, and what it gives that to work with: the request's facts, a way to hold the turn and say
// what it is doing, and the folder its session works in. The turn owns this and never depends on what implements it;
// the harness module implements it and :app hands the one to the other.
package splice.head.port

import kotlinx.serialization.json.JsonObject
import splice.core.failure.Decline
import splice.core.turn.ToolSurfaceRules
import splice.upstream.RoundInterceptor
import java.nio.file.Path

/** What works beside the turns of one head: called before each request goes upstream, for any thread, whichever turn
 *  of it this is. */
public interface TurnHarness {
    /** What the harness makes of [request], while [turn] is held if it must be. [request] is null for a request the
     *  harness reads nothing of. */
    public suspend fun around(request: HarnessRequest?, turn: HarnessTurn): HarnessEnd

    /** What the harness would add to [request] were [turn] sent now, with nothing called, waited for or held: the
     *  texts its thread's capabilities placed, and in [HarnessEnd.Go.sending] the request it would send in place of
     *  [HarnessTurn.sending] (its tools offered, the calls its session keeps put back). What `count_tokens` counts
     *  beside the client's own bytes (decision 15). */
    public suspend fun adding(request: HarnessRequest, turn: HarnessTurn): HarnessEnd.Go = HarnessEnd.Go(emptyList())

    /** The head stops: every held turn stops waiting and goes on as today, and no turn is held from now on. */
    public fun stop()

    /** The head hands over: existing model tool calls drain. Only tools with a handover protocol accept new calls. */
    public fun retire()

    /** Waits, at most [withinMs], until the calls still worked for turns that have ended are done and kept. */
    public suspend fun finish(withinMs: Long)

    /** The head runs again after a stop: turns are held again. */
    public fun started()
}

/** What the harness needs of one turn: its id, whether it can be held, its session's folder, and a way to hold it. */
public interface HarnessTurn : TurnHolding {
    /** The session's active tool permissions, independent of observation and correlation headers. */
    public val toolPolicy: ToolSurfaceRules? get() = null

    /** The id the turn is known by upstream, which the harness's records and its workers carry. */
    public val id: String

    /** False where the turn cannot be held (a request that does not stream). */
    public val holdable: Boolean

    /** A model tool may have effects even if this turn never receives its result. */
    public fun toolStarted() {}

    /** The folder session [session] works in, or null when the session is unknown. */
    public fun folder(session: String?): Path?

    /** The request the turn sends, in Anthropic's Messages shape: as its provider built it on a head whose provider
     *  sends Messages, the client's own on any other (decision 12, Modes). */
    public val sending: JsonObject

    /** The turn worked [calls] calls of tools splice answers and waited [ms] for them: its row says both (decision 15). */
    public fun toolsWorked(calls: Int, ms: Long) {}

    /** Asked before the calls that lead to another round are worked: why the turn ends here, in words its person
     *  reads, when what its rounds have billed so far has used up a budget or a cap it is held to; null while it may
     *  go on (decision 15). */
    public fun spentOut(): String? = null

    /** The request the provider sends for [body], a request in Anthropic's Messages shape that follows [sending]:
     *  built the way the turn's own was, with the texts the turn's capabilities placed. Null on a head whose provider
     *  sends Messages, where a round's own request is the one the harness builds on (decision 12, Modes). */
    public fun built(body: JsonObject): JsonObject? = null
}

/** Holds a turn while its capabilities work: the response opens and is pinged, the turn's notice is off and its
 *  place in the head's queue is given back; [release] takes one again before the turn goes on, and hears what the
 *  hold was, however it ended: the work done, a refusal, or the client leaving while it waited. */
public interface TurnHolding {
    public suspend fun hold()

    /** The held turn now says [message], drawn in [color] (one of the status line's colour names), on its session's
     *  status line, and its age starts again: a capability's own message as its work starts, then each progress line
     *  its worker sends (docs/specs/harness.md, decision 7). A turn that is not held says nothing. */
    public fun says(message: String, color: String)

    /** The held turn says [message] as [says] does, and goes on saying it past [release], until its answer begins:
     *  what a hold whose work stopped early says while the turn goes on without it (decision 9). A turn that is not
     *  held says nothing. */
    public fun saysUntilAnswered(message: String, color: String)

    public suspend fun release(held: Held)
}

/** A hold as the turn's record keeps it: the capabilities it was held on, in order, for how long, and each one whose
 *  work failed or was stopped, as `<capability>: <reason>` (decision 6). */
public data class Held(val on: List<String>, val ms: Long, val failed: List<String> = emptyList())

/** What the harness makes of one request. */
public sealed class HarnessEnd {
    /** The request goes on carrying [texts], in order, at the end of its first user message. [skipped] names each
     *  capability its rule named that was not called, as `<capability>: <reason>` (decision 9). [sending], when set,
     *  is the request it sends in place of the one it built (the model's tools offered and its calls put back,
     *  decision 12), and [rounds] answers the calls the model makes of a capability in each of its rounds. */
    public data class Go(
        val texts: List<String>,
        val skipped: List<String> = emptyList(),
        val sending: JsonObject? = null,
        val rounds: RoundInterceptor? = null,
    ) : HarnessEnd()

    /** The turn is refused, and nothing goes upstream. */
    public data class Refused(val why: Decline) : HarnessEnd()
}
