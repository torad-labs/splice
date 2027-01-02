// NEW: builds the follow-up RoundBody when an `on_stop` hook answers Continue, split from HookRounds.
package splice.harness.hook

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.parse.lenientJson
import splice.core.util.JsonScalars
import splice.harness.agent.AgentAsk
import splice.harness.agent.AgentWire
import splice.harness.agent.USER
import splice.upstream.RoundBody

internal sealed class RoundDecision {
    data object Pass : RoundDecision()
    data class Rewrite(val blocks: List<JsonObject>) : RoundDecision()
    data class Replace(val text: String) : RoundDecision()

    /** Another round, asked for by [text], after the answer [blocks] the hooks settled on. */
    data class Continue(val text: String, val blocks: List<JsonObject>) : RoundDecision()
    data class Refuse(val mode: String, val reason: String) : RoundDecision()
}

/** The request after an `on_stop` hook continued the turn. */
internal class HookContinue(
    private val wire: AgentWire,
    private val next: AgentAsk,
) {
    /** [body], the request the pass began with, with what the pass [came] to after it (the calls splice answered and
     *  their results, then the answer) and [followUp] as the person's next message. [produced] is every message earlier
     *  continues put there, and gains these. */
    fun build(
        body: RoundBody,
        produced: MutableList<JsonObject>,
        came: List<JsonObject>,
        followUp: String,
    ): RoundBody? {
        val userBlock = buildJsonObject {
            put("type", "text")
            put("text", JsonPrimitive(followUp))
        }
        val made = came + wire.message(USER, listOf(userBlock))
        val reqObj = (body as? RoundBody.Tree)?.element as? JsonObject
            ?: JsonScalars.objectOrNull(lenientJson, body.text)
        val built = next.next(reqObj, produced + made, made) ?: return null
        produced += made
        return RoundBody.Tree(built)
    }
}
