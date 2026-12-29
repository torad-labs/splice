// NEW: server mode (docs/specs/server-mode.md, F5). A turn the server listener relayed carries the id it named it by
// (TurnRelay.servedTurn); once its row is written the head tells the listener how it went, from that row's own
// numbers: the bill as the provider reported it (never scaled for the client's window), its price at the model's
// rate card, the time to its first word, the server of the pool that took it, the speed a llama-server reported, and
// the longest its answer fell silent after its first word (F6).
// A turn no listener relayed tells nobody anything.
package splice.head.usage

import splice.core.model.TurnBill
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.perf.PerfSnapshot
import splice.core.server.ServedTokens
import splice.core.server.ServedTurn
import splice.core.server.ServedTurns
import splice.core.server.TurnPace
import splice.core.server.TurnSpeed
import splice.core.turn.TurnMeta

/** The counters whose presence says a round of the turn named its tokens: the last round's, and an earlier one's when
 *  the last named none. */
private val BILLED_TOKENS = setOf(
    PerfKeys.IN_TOKENS,
    PerfKeys.OUT_TOKENS,
    PerfKeys.ABSORBED_IN_TOKENS,
    PerfKeys.ABSORBED_OUT_TOKENS,
)

internal class ServedTurnReport(private val served: ServedTurns, private val price: TurnPrice) {

    /** The head's reading of one row it wrote: [meta]'s turn ended on [outcome], with [snap] as its row carries it. */
    fun ended(meta: TurnMeta, outcome: String, snap: PerfSnapshot, way: ServedWay = ServedWay()) {
        val id = meta.route.relay.servedTurn ?: return
        val model = meta.route.upstreamModel
        val row = snap.counters
        val total = TurnBill.total(row)
        val billed = BILLED_TOKENS.any(row::containsKey)
        val tokens = ServedTokens(total.input + total.cacheRead + total.cacheWrite, total.cacheRead, total.output)
        val firstWord = snap.marks[PerfKeys.FIRST_DELTA]
        val turn = ServedTurn(
            model = model,
            upstream = way.upstream,
            outcome = outcome,
            tokens = tokens.takeIf { billed },
            costUsd = price.usd(model, row),
            pace = TurnPace(ttftMs = firstWord, stallMs = stall(row), timedOut = way.timedOut),
            speed = way.speed,
        )
        served.ended(id, turn)
    }

    /** The longest silence between the words the turn streamed to its client, after its first; 0 when none was
     *  longer than a pacer tick, and null when it streamed no words. */
    private fun stall(row: Map<String, Long>): Long? {
        if (!row.containsKey(PerfKeys.ARRIVAL_BURSTS)) return null
        return row[PerfKeys.ARRIVAL_SILENCE_MAX_MS] ?: 0L
    }

    /** [meta]'s row waits on a round its turn left streaming: the listener that relayed it is told, so it waits for
     *  the row instead of recording a request that billed nothing. */
    fun waits(meta: TurnMeta) {
        meta.route.relay.servedTurn?.let(served::held)
    }
}

/** Where a turn went beyond its row: the pool's server that took it, how fast that server worked, and whether the
 *  server's deadline on its silence ended it (#791). */
internal data class ServedWay(
    val upstream: String? = null,
    val speed: TurnSpeed? = null,
    val timedOut: Boolean = false,
)
