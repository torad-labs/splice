package splice.head.perf

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import splice.core.model.TurnPrice
import splice.core.perf.PerfRowWire
import splice.core.perf.PerfRowWire.Flag
import splice.core.perf.PerfRowWire.Text
import splice.core.perf.PerfTurnIds
import splice.core.turn.TurnAgent
import splice.core.turn.TurnRelay
import splice.upstream.transport.HeaderRedaction

/** The string facts a perf row carries beside the numeric snapshot. */
public data class PerfRowMeta(
    /** Null for a request splice refused at the gate before its body was read: no model was chosen, and the row
     *  then carries none rather than a stand-in. */
    val model: String?,
    val outcome: String,
    val compact: Boolean,
    /** The client's session tag (first 8 of x-claude-code-session-id), so an abort or a stall in
     *  the perf log is attributable to ONE Claude Code session in a single grep (2026-09-02: seven
     *  client aborts in two hours could only be tied to sessions by cross-reading transcripts). */
    val session: String? = null,
    val account: PerfAccount = PerfAccount(),
    val failure: PerfFailure = PerfFailure(),
    val transcript: PerfTranscriptIds = PerfTranscriptIds(),
) {
    /** What the turn's capabilities did (docs/specs/harness.md, decision 10), on every row: 0 and null for a turn they
     *  did not touch. */
    internal fun putHeldFacts(into: JsonObjectBuilder) {
        into.put(PerfRowWire.CAPABILITY_TEXT_CHARS, transcript.held.textChars)
        Text.HELD_ON.put(into, transcript.held.on)
        into.put(PerfRowWire.HELD_MS, transcript.held.ms)
        // Only where it happened: a dialect that could not place a text left the body as the client sent it.
        if (transcript.held.unplaced) Flag.UNPLACED.put(into, true)
        // Only where it happened: a capability its rule named that was not called, and one whose work failed or was
        // stopped, each with its reason (decisions 6 and 9).
        transcript.held.skipped?.let { Text.SKIPPED.put(into, it) }
        transcript.held.failed?.let { Text.FAILED.put(into, it) }
    }

    /** Why the turn failed, beside its outcome tag: the cause, the retry loop's own attempt count (only when non-zero,
     *  so a row without retries is unchanged) and, V4-444, the upstream's own words where the upstream is what failed.
     *  Those words lose the value of any header they quote (fix 4, Oct 27): the console reads this row, and a refusal
     *  that quotes the request's headers would otherwise show the turn state there. */
    internal fun putFailureFacts(into: JsonObjectBuilder) {
        failure.cause?.let { Text.CAUSE.put(into, it) }
        if (failure.layers > 0) into.put(PerfRowWire.LAYERS, failure.layers)
        failure.providerMessage?.let { Text.PROVIDER_MESSAGE.put(into, HeaderRedaction.redactText(it)) }
    }

    /** The Claude Code subagent that sent the turn and the agent that started it, only where the request named them
     *  (desktop-full, df-turn-headers): a session's own turns carry neither. */
    private fun putAgent(into: JsonObjectBuilder, agent: TurnAgent) {
        agent.id?.let { Text.AGENT_ID.put(into, it) }
        agent.parent?.let { Text.PARENT_AGENT_ID.put(into, it) }
    }

    /** These optional string facts never enter the row's numeric snapshot. */
    internal fun putTranscriptFacts(into: JsonObjectBuilder) {
        transcript.sessionId?.let { Text.SESSION_ID.put(into, it) }
        transcript.responseMessageId?.let { Text.RESPONSE_ID.put(into, it) }
        transcript.messagesHash?.let { Text.MESSAGES_HASH.put(into, it) }
        putAgent(into, transcript.relay.agent)
        transcript.relay.door?.let { Text.DOOR.put(into, it) }
        // A Context Getter's request names the session it worked for, so the two can be joined (decision 10).
        transcript.relay.workedFor?.let { Text.WORKED_FOR.put(into, it) }
        transcript.turns.trace?.let { Text.TRACE.put(into, it) }
        transcript.turns.request?.let { Text.REQUEST.put(into, it) }
        // V4-444: whether a capture was kept for this turn, said OUTRIGHT on every row. A null `turn` already
        // implied it, but a reader cannot tell "no capture was kept" from "the id is missing" out of an absence,
        // and the console has to choose between an open-the-request control and a reason there is none.
        Flag.CAPTURE.put(into, transcript.turns.trace != null)
    }
}

/** The login that carried a turn, whether its prompt cache started cold, and the card its spend is priced at. [label]
 *  null means no account was proved for the turn, and then the row carries neither of the first two facts. [price] is the
 *  serving route's own card, for the books it counts into (its session totals): a route over books another route built
 *  never inherits that route's rates. Null leaves it to the books' own. */
public data class PerfAccount(
    val label: String? = null,
    val cacheCold: Boolean = false,
    val price: TurnPrice? = null,
)

/** Why a turn failed and how hard the retry loop tried, beside the outcome tag on its perf row. */
public data class PerfFailure(
    /** V4-117: WHY this turn failed, as the cause's persisted name (splice.core.failure.PersistedCause), so a
     *  perf row can be grouped by cause rather than by the wire type the client happened to be told (the two
     *  differ by design — see ClientWire). Null for a turn that did not fail. */
    val cause: String? = null,
    /** V4-117: how many upstream attempts the retry loop made, as RECORDED by the loop itself.
     *  Written only when it is non-zero, so a row without retries looks exactly as it did before
     *  this field existed — the alternative would put layers=0 on every success in the file. */
    val layers: Int = 0,
    /** V4-444: what the PROVIDER said, in its own words, when the provider is the one that reported the failure.
     *  Null everywhere else, and splice's own sentence is never written here: the console shows this as the
     *  upstream speaking, so a gateway-authored line under that label would be a misattribution. The caller
     *  bounds it the way the client-facing failure text is bounded. */
    val providerMessage: String? = null,
)

/** The ids that join a perf row to the rest of the record: the trace turn and request turn, the full client
 *  session, the client-facing response message (V4-354), and the conversation key the in-memory preflight
 *  measurements use. Each is optional: a head with no trace, or a turn that never reached a client, has none. */
public data class PerfTranscriptIds(
    /** V4-345: the id of the trace turn that recorded this turn's request and answer, on a head that
     *  keeps a trace, so the console opens the request a person clicked by its id rather than guessing
     *  it by time. Null on a head that keeps none, and then the row carries no `turn`. */
    val turns: PerfTurnIds = PerfTurnIds(),
    /** The full client session id, for joining the local transcript without guessing by timestamp or
     *  the shortened session tag. */
    val sessionId: String? = null,
    /** Splice's client-facing response message id, for the same join. */
    val responseMessageId: String? = null,
    /** Same stable first-prompt key the provider uses, only for in-memory preflight measurements. */
    val conversationKey: String? = null,
    /** The hash of the request's messages, on a request that named a session: Requests links a cut turn's row to
     *  the re-send of the same messages in the same session. */
    val messagesHash: String? = null,
    /** What the listener in front of the head said of the turn: the door it came through (desktop-door, decision 7),
     *  and the session a Context Getter's request worked for (docs/specs/harness.md, decision 10). A turn that came
     *  straight to its head has neither, and its row carries no `door` and no `worked_for`. */
    val relay: TurnRelay = TurnRelay(),
    /** Which capabilities held the turn and what they placed (docs/specs/harness.md, decision 10): like the door, how
     *  the turn reached its provider, joined to the capabilities splice.toml names. */
    val held: PerfHeld = PerfHeld(),
)

/** What a turn's capabilities did: the size of the text its request carried, the capabilities it was held on, in
 *  order and joined by commas (null when it was not held), and how long it was held. */
public data class PerfHeld(
    val textChars: Long = 0L,
    val on: String? = null,
    val ms: Long = 0L,
    /** A text a capability returned that the head's dialect could not place, so the request went without it. */
    val unplaced: Boolean = false,
    /** The capabilities the rule named that were not called, each `<capability>: <reason>`, joined by `; `. */
    val skipped: String? = null,
    /** The capabilities whose work failed or was stopped, each `<capability>: <reason>`, joined by `; `. */
    val failed: String? = null,
)
