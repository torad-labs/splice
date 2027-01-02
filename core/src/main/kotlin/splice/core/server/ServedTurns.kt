// NEW: server mode (docs/specs/server-mode.md, F5). What a head tells the server listener about a turn the listener
// relayed to it, so the ledger row of that request carries the head's own reading of it: the model it asked, the
// server of the provider's pool that answered, the tokens the provider billed (raw, before any window scaling the
// client is shown), the price from the model's rate card, and how fast a self-hosted model server read the prompt and
// wrote the answer (llama-server's `timings`). Never a word of the prompt or the answer.
//
// The listener names each turn it relays with a fresh id in SERVED_TURN_HEADER (TurnRelay) and waits on the board for that id once
// the answer has ended; the head, when its turn's row is written, ends the id on the board. Both run in one JVM, so the
// board is a map. An id nobody expects (a head reached some other way) is dropped, so nothing accumulates.
//
// A turn can be several requests to its provider: when its model calls a tool splice answers, the head works the call
// and asks the provider again inside the same turn (docs/specs/harness.md, decision 12). Before each such round the
// head asks the board whether the turn may go on, saying what it has billed so far (RoundGate): the listener that
// relayed it answers from the budgets and the token cap its person is held to (server-mode.md, F3 and F12).
//
// A row can be written long after its answer ended: code mode returns a turn while the round that writes its script
// still streams, and that round's bill lands on the turn's row only once it settles (SourceRowHold). The head says so
// as the turn ends (held), and the listener then waits for the row instead of recording a request that billed nothing.
package splice.core.server

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** How fast a model server worked one turn: prompt tokens it read a second ([prefillTps]) and answer tokens it wrote a
 *  second ([decodeTps]), as llama-server's `timings` report them; null where the server reported none. */
public data class TurnSpeed(val prefillTps: Double?, val decodeTps: Double?)

/** When a turn's words came: [ttftMs] after it arrived the first did, and [stallMs] the longest it then waited for
 *  the next (F6); each null where the turn said nothing, and [stallMs] null where it streamed no words to its client.
 *  [timedOut] says the server's own deadline on a silence after the first word ended it (`stream_idle_seconds`,
 *  #791): a gateway timeout, whatever the turn's outcome tag reads. */
public data class TurnPace(val ttftMs: Long?, val stallMs: Long? = null, val timedOut: Boolean = false)

/** One served turn as its head saw it end. [outcome] is the head's outcome tag (splice.core.perf.OutcomeTag), tokens
 *  are null when the provider billed none, and [costUsd] is null when the model has no rate card. [tokens] and
 *  [costUsd] are every request's the turn made to its provider, and [loop] says how many those were. */
public data class ServedTurn(
    val model: String,
    val upstream: String?,
    val outcome: String,
    val tokens: ServedTokens?,
    val costUsd: Double?,
    val pace: TurnPace,
    val speed: TurnSpeed?,
    val loop: TurnLoop = TurnLoop(),
)

/** What one turn was beyond a single request (docs/specs/harness.md, decision 15): the [rounds] its bill is the sum
 *  of (requests to its provider: 1 for an ordinary turn, 0 for one that reached none), the calls of tools splice
 *  answers that it worked ([toolCalls]), how long the turn was held while they worked ([toolMs]), and the limit that
 *  ended it between its rounds ([endedBy]), null for a turn none ended. */
public data class TurnLoop(
    val rounds: Long = 0,
    val toolCalls: Long = 0,
    val toolMs: Long = 0,
    val endedBy: TurnLimit? = null,
)

/** A limit that ends a turn between its rounds once what the turn billed has used it up, by the name a ledger row
 *  gives it ([wire]): its person's budget, their team's, the tokens its person may use in a minute, and the daily
 *  budget of the provider that serves it. */
public enum class TurnLimit(public val wire: String) {
    PERSON_BUDGET("person_budget"),
    TEAM_BUDGET("team_budget"),
    TOKENS_PER_MINUTE("tokens_per_minute"),
    PROVIDER_BUDGET("provider_budget"),
}

/** Why a turn ends between two of its rounds: the [limit] it used up, and [why] in words its person reads. */
public data class SpentLimit(val limit: TurnLimit, val why: String)

/** What a turn has billed so far, asked between its rounds: its tokens as its row will count them, and their price at
 *  the model's rate card, null where the model has none. */
public data class ServedSpend(val tokens: ServedTokens, val costUsd: Double?)

/** Whether a served turn may go on to another round, asked by its head before it works the calls that lead to one. */
public fun interface RoundGate {
    /** Why the turn ends here having spent [soFar]; null while it may go on. */
    public fun ends(soFar: ServedSpend): SpentLimit?
}

/** The tokens one turn billed: every prompt token, the share of them read from the prompt cache, and the answer's. */
public data class ServedTokens(val prompt: Long, val cached: Long, val completion: Long)

/** Where a head ends a served turn. */
public interface ServedTurns {
    public fun ended(id: String, turn: ServedTurn)

    /** [id]'s row waits on a round its turn left streaming, so its head ends it later than its answer ended: once that
     *  round settles, or when the head stops. */
    public fun held(id: String)

    /** Why turn [id] ends here, between two of its rounds, having spent [soFar]; null while it may go on, and for a
     *  turn nobody gates. */
    public fun ends(id: String, soFar: ServedSpend): SpentLimit? = null
}

/** The daemon's one board between its heads and its server listener. */
public class ServedTurnBoard : ServedTurns {
    private val waiting = ConcurrentHashMap<String, CompletableFuture<ServedTurn>>()

    // The expected turns whose heads said their rows come later than their answers.
    private val late: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // The expected turns whose listeners answer for them between rounds.
    private val gates = ConcurrentHashMap<String, RoundGate>()

    /** The turn [id] will be, once its head ends it. Call before the turn is relayed and [forget] it after. [gate],
     *  when given, answers for the turn between its rounds. */
    public fun expect(id: String, gate: RoundGate? = null): CompletableFuture<ServedTurn> {
        if (gate != null) gates[id] = gate
        return waiting.computeIfAbsent(id) { CompletableFuture() }
    }

    override fun ends(id: String, soFar: ServedSpend): SpentLimit? = gates[id]?.ends(soFar)

    override fun ended(id: String, turn: ServedTurn) {
        waiting[id]?.complete(turn)
    }

    override fun held(id: String) {
        late += id
        // An id nobody expects, or one forgotten meanwhile, is dropped here too.
        if (!waiting.containsKey(id)) late -= id
    }

    /** Whether [id]'s head said its row waits on a round still streaming. */
    public fun holds(id: String): Boolean = id in late

    public fun forget(id: String) {
        waiting.remove(id)
        late.remove(id)
        gates.remove(id)
    }
}
