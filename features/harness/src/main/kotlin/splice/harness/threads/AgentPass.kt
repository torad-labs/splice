// NEW: what one pass of a request through AgentRounds came to (docs/specs/harness.md, decision 12, Hooks around the
// answered calls). A mode's `response` and `on_stop` hooks wrap the pass: they are told what the client would be sent,
// and a turn one of them continues goes on from everything the provider produced and splice answered.
package splice.harness.threads

import kotlinx.serialization.json.JsonObject
import splice.harness.agent.AgentWire
import splice.upstream.RoundResult

/** [result] ended the pass. The client's copy of it is [earlier], the blocks of the rounds splice answered, then
 *  [last], the last round's; [answered] is those earlier rounds as the provider takes them back, the model's messages
 *  and the results of its calls. */
internal class AgentPass(
    val result: RoundResult,
    private val earlier: List<JsonObject>,
    private val last: List<JsonObject>,
    private val answered: List<JsonObject>,
    /** splice ended the turn at a limit, its model's last calls not run: the model did not stop by itself. */
    val limited: Boolean,
) {
    private val wire = AgentWire()

    /** Every block the client would be sent, in order: none of a call splice answers. */
    val shown: List<JsonObject> get() = earlier + last

    /** The pass as messages that follow its request, ending in [blocks], the answer the hooks settled on. The blocks
     *  of the earlier rounds are in [answered] already, so an answer that begins with them is not said twice. */
    fun messages(blocks: List<JsonObject>): List<JsonObject> {
        if (answered.isEmpty()) return listOf(wire.message(wire.assistant, blocks))
        val own = if (blocks.take(earlier.size) == earlier) blocks.drop(earlier.size) else blocks
        val answer = own.dropLastWhile(wire::isThinking).ifEmpty { null }
        return answered + listOfNotNull(answer?.let { wire.message(wire.assistant, it) })
    }
}
