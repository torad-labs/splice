// NEW: the harness in the drive (docs/specs/harness.md, decisions 3, 5 and 6). Before a turn's first round, its
// capabilities run while it is held, and the texts its thread carries are placed in its first user message through
// one function, on its first turn and on every later one; a refusal ends the turn before anything goes upstream.
package splice.head.turn

import kotlinx.serialization.json.JsonObject
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.perf.PerfKeys
import splice.core.turn.ToolShapeOutcome
import splice.core.turn.ToolSurfaceRules
import splice.core.util.WallClock
import splice.head.compact.SessionProjectLookup
import splice.head.port.HarnessEnd
import splice.head.port.HarnessTurn
import splice.head.port.Held
import splice.head.port.TurnHarness
import splice.head.surface.SurfaceBody
import splice.head.usage.RoundSpend
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.retry.InflightGate
import splice.upstream.transport.TurnDeclined
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal class HarnessStep(
    private val provider: Provider,
    private val harness: TurnHarness?,
    private val folders: SessionProjectLookup,
    /** Where a held turn says what it is doing, and the wall clock its message is dated by. */
    private val liveTurns: LiveTurns,
    private val wall: WallClock,
    /** What a turn is asked between its rounds: whether what it has billed so far lets it go on (decision 15). */
    private val spend: RoundSpend,
) {
    /** The gate slots of the turns held on a capability right now: a slot is one turn's, compared by identity. */
    private val held: MutableSet<InflightGate.Slot> = ConcurrentHashMap.newKeySet()

    /** Runs [drive]'s capabilities and places what its thread carries; the refusal that ends the turn, else null.
     *  [holdable] is false for a turn whose response cannot be held open (one that does not stream). */
    suspend fun before(drive: TurnDrive, holdable: Boolean): TurnDeclined? {
        val harness = harness ?: return null
        val request = drive.inputs.harness ?: return null
        val holding = Holding(drive, holdable)
        val end = try {
            harness.around(request, holding)
        } finally {
            held -= drive.slot
        }
        return when (end) {
            is HarnessEnd.Refused -> TurnDeclined(FailureCause.Splice.Declined(end.why))
            is HarnessEnd.Go -> place(end, drive, holding)
        }
    }

    private fun place(end: HarnessEnd.Go, drive: TurnDrive, holding: Holding): TurnDeclined? {
        val sending = end.sending
        val shape = sending?.let(holding::shaped)
        if (shape is ToolShapeOutcome.Refused) {
            val refusal = Decline.ToolPolicyDisallowed(shape.reason)
            return TurnDeclined(FailureCause.Splice.Declined(refusal))
        }
        val body = (shape as? ToolShapeOutcome.Shaped)?.request ?: sending
        val built = body?.let(holding::rebuilt) ?: drive.inputs.built
        val placing = holding.placed(built, end.texts)
        holding.texts = end.texts
        if (placing.chars > 0 || end.sending != null) drive.place(placing.turn)
        end.rounds?.let(drive::answering)
        drive.recordHeld(
            drive.held.copy(
                textChars = placing.chars,
                unplaced = placing.unplaced,
                skipped = end.skipped.joinToString("; ").ifEmpty { null },
            ),
        )
        return null
    }

    /** The head stops: every held turn stops waiting and goes on as today (docs/specs/harness.md, decision 6).
     *  Answers the slots of the turns that were held, which the stop keeps to their end instead of cutting them. */
    fun stop(): Set<InflightGate.Slot> {
        val kept = HashSet(held)
        harness?.stop()
        return kept
    }

    /** The head hands over: pre-turn waits end but a turn held on an admitted model call keeps waiting. */
    fun retire(): Set<InflightGate.Slot> {
        val kept = HashSet(held)
        harness?.retire()
        return kept
    }

    /** Waits, at most [withinMs], for the calls whose turns have ended (docs/specs/harness.md, decision 12). */
    suspend fun finish(withinMs: Long) {
        harness?.finish(withinMs)
    }

    /** The head runs again: turns are held again. */
    fun started() {
        harness?.started()
    }

    /** The request with the texts placed so far, their size, and whether one could not be placed. */
    private data class Placing(val turn: BuiltTurn, val chars: Long = 0L, val unplaced: Boolean = false)

    /** The turn held as a usage-limit hold holds one: the response opens at once and is pinged, the notice for a
     *  long silent turn is off, and the turn gives its place in the head's queue back until it goes on. Its record
     *  says what the hold was before anything else is undone, so a turn the client left mid-hold keeps it too. */
    private inner class Holding(private val drive: TurnDrive, override val holdable: Boolean) : HarnessTurn {
        override val toolPolicy: ToolSurfaceRules? get() = drive.inputs.surface?.policy
        override val id: String = drive.sentTurnId()

        // A hook may have replaced the whole request. Do not replace admission evidence with rebuild counts.
        fun shaped(body: JsonObject): ToolShapeOutcome? {
            val surface = drive.inputs.surface?.copy(events = null) ?: return null
            return when (val shape = surface.shapeAnthropicRequest(body)) {
                is ToolShapeOutcome.Refused -> shape
                is ToolShapeOutcome.Shaped ->
                    shape.copy(request = SurfaceBody.declarations(shape.request, surface.policy))
            }
        }

        override val sending: JsonObject get() = drive.inputs.rebuild?.asked ?: drive.inputs.built.requestBody

        /** The texts the turn's capabilities placed, set once they ran, for every later round's request. */
        @Volatile var texts: List<String> = emptyList()

        /** The turn sending [body], a request in Messages shape: as it is where the provider sends Messages, else the
         *  provider's own request for it. */
        fun rebuilt(body: JsonObject): BuiltTurn =
            drive.inputs.rebuild?.built(body, drive.inputs.built) ?: drive.inputs.built.sending(body)

        override fun built(body: JsonObject): JsonObject? {
            drive.inputs.rebuild ?: return null
            val shaped = when (val result = shaped(body)) {
                is ToolShapeOutcome.Refused -> return null
                is ToolShapeOutcome.Shaped -> result.request
                null -> body
            }
            val next = placed(rebuilt(shaped), texts).turn
            drive.sendingNext(next)
            return next.requestBody
        }

        /** The one function every request of a thread gets its capabilities' texts through, in the order they ran,
         *  in the dialect's own shape. */
        fun placed(built: BuiltTurn, texts: List<String>): Placing =
            texts.fold(Placing(built)) { placing, text ->
                val next = provider.withFirstUserText(placing.turn, text)
                // The same instance back says the dialect could not place it: the body goes as it is, and the row
                // says so.
                if (next === placing.turn) {
                    placing.copy(unplaced = true)
                } else {
                    Placing(next, placing.chars + text.length, placing.unplaced)
                }
            }

        override fun toolStarted() {
            drive.signals.agentTool.markStarted()
        }

        override fun folder(session: String?): Path? = folders(session)

        override fun toolsWorked(calls: Int, ms: Long) {
            drive.perf.add(PerfKeys.SPLICE_TOOL_CALLS, calls.toLong())
            drive.perf.add(PerfKeys.SPLICE_TOOL_MS, ms)
        }

        override fun spentOut(): String? =
            spend.ends(drive.meta, drive.rawRoundUsage(), drive.accountLabel.of(drive.account?.account?.label))
                ?.also { drive.recordEndedBy(it.limit) }?.why

        /** True while the turn is held: a progress line its worker's reader hears after the wait was cut says nothing,
         *  so a turn gone on never shows a message from its hold. Guarded by this. */
        private var heldNow = false

        override suspend fun hold() {
            held += drive.slot
            synchronized(this) { heldNow = true }
            drive.channel.statusGate?.open()
            drive.emitter.ensureStarted()
            drive.emitter.holding(true)
            drive.slot.yieldPermit()
            drive.watchdog.holdStarted()
        }

        override fun says(message: String, color: String) = said(message, color, untilAnswered = false)

        override fun saysUntilAnswered(message: String, color: String) = said(message, color, untilAnswered = true)

        private fun said(message: String, color: String, untilAnswered: Boolean) {
            synchronized(this) {
                if (heldNow) liveTurns.says(drive.slot, message, color, wall(), untilAnswered)
            }
        }

        /** A turn held more than once (the model called a capability in more than one round) keeps every hold, in order,
         *  and their time together. */
        override suspend fun release(held: Held) {
            this@HarnessStep.held -= drive.slot
            val before = drive.held
            val on = (listOfNotNull(before.on) + held.on).joinToString(",").ifEmpty { null }
            val failed = (listOfNotNull(before.failed) + held.failed).joinToString("; ").ifEmpty { null }
            drive.recordHeld(before.copy(on = on, ms = before.ms + held.ms, failed = failed))
            synchronized(this) {
                heldNow = false
                liveTurns.quiet(drive.slot)
            }
            try {
                drive.emitter.holding(false)
                drive.slot.retakePermit()
            } finally {
                drive.watchdog.holdEnded()
            }
        }
    }
}
