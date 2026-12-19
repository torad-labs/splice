// JSON row projection for GET /api/perf/turns, split out of PerfRoutes so wire serialization is isolated from
// query parsing and window reduction.
package splice.usage.perf

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.perf.PerfKeys
import splice.core.perf.PerfRowWire.TS
import splice.core.perf.SpeedCounters

/** Encodes one [PerfRow] into the wire JSON shape consumed by `/api/perf/turns`. */
internal class PerfRowEncoder {
    /** One row as the console renders it: the numeric bag spread under its own keys, then the named
     *  facts written OVER it, so a key the writer put in both is reported by the typed fact and never
     *  by the bag. `ts` is the only such key today and is skipped from the bag to avoid writing it
     *  twice; the ordering is what makes that a safety net rather than a coincidence. */
    fun encode(
        row: PerfRow,
        gaps: TurnPriceGap,
        tags: ProjectTags,
        reading: AccountReading,
    ): JsonObject = buildJsonObject {
        row.fields.forEach { (key, value) -> if (key != TS) put(key, value) }
        put(TS, row.ts)
        put("outcome", row.outcome)
        put("cause", row.cause)
        // ABSENT STAYS ABSENT. A missing `model` or `compact` is a legacy or torn row and is reported as null,
        // rather than filled in with a value the file does not contain.
        put("model", row.facts.model)
        put("session", row.facts.session)
        // The project object the session rows carry; null where the session is unknown or outside every project.
        put("project", row.facts.session?.let(tags::of) ?: JsonNull)
        // A Compare models send: no session, no project, and never "no project"; the console groups it by this field.
        put("compare", row.fields[PerfKeys.COMPARE] == 1L)
        // What a session with no name is called, from the same snapshot; null where it has a name or none is readable.
        put("title", row.facts.session?.let(tags::titleOf))
        put("account", reading.key(row.facts.account))
        put("account_label", reading.label(row.facts.account))
        put("compact", row.facts.compact)
        // the first turn on an account the session was not on: its cache is cold (v0.4.0 section 11); null before the field
        put("cache_cold", row.facts.cacheCold)
        // V4-444: whether prompts and answers were saved for this turn, and what the upstream itself said when the
        // upstream is what failed. Both pass through as the writer set them, null where the row carries neither.
        put("capture", row.facts.captured)
        put("provider_message", row.facts.providerMessage)
        // The capabilities the turn was held on, comma-joined, null where it was not held (docs/specs/harness.md).
        put("held_on", row.transcript.held.on)
        // A capability its rule named that was not called, and one whose work failed or was stopped, each with its
        // reason; null where none was (decisions 6 and 9).
        put("capability_skipped", row.transcript.held.skipped)
        put("capability_failed", row.transcript.held.failed)
        // V4-345: the trace turn the console opens this row's request by; null where none was kept.
        put("turn", row.turn)
        put("turn_id", row.turnId)
        put("session_id", row.transcript.sessionId)
        // desktop-full (df-turn-headers): the Claude Code subagent that sent the turn and the agent that started it,
        // null on a session's own turns
        put("agent_id", row.transcript.agent.id)
        put("parent_agent_id", row.transcript.agent.parent)
        // Requests links a request splice cut on a restart to the client's re-send: same session, same messages
        put("messages_hash", row.transcript.messagesHash)
        // desktop-door (decision 7): `desktop` on a turn that came through Claude Desktop's door, null on every other
        put("door", row.transcript.door)
        // A Context Getter's request: the session it worked for, so the two join (docs/specs/harness.md, decision 10)
        put("worked_for", row.transcript.workedFor)
        // The daemon uses the head's card, as the exact trace read does (TraceRoute.turnJson), and the
        // same classification the window's counters are folded by says why a row has no figure: null
        // cost_reason exactly where cost_usd is a number, so the console never has to guess which it is.
        put("cost_usd", gaps.usd(row))
        put("cost_reason", gaps.of(row)?.wire)
        // A plan covered this request: what it would have cost at the API rates, kept apart from any cost.
        put("plan_value_usd", gaps.value(row).takeIf { gaps.onPlan(row) })
        // gpt-speed: the speed the request asked for and the one it was served at, in words, over the codes the row
        // stores them as; null on a row that names no speed.
        put(PerfKeys.SPEED_ASKED, SpeedCounters.asked(row.fields)?.word)
        put(PerfKeys.SPEED, SpeedCounters.served(row.fields)?.word)
    }
}
