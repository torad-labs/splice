// NEW: the agent's call (docs/specs/harness.md, decision 12, Kept). Which kept call each of a client's assistant messages
// is the copy of. A copy the client sent back as it was shown is known by its content. Claude Code also sends one back
// without its thinking blocks (seen with Haiku, Dec 2026), so a copy whose content no longer matches is known by the
// ids of the tool calls it holds, and one without calls by its text where only one message and one kept call have it.
package splice.harness.threads

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.harness.agent.AgentWire

internal class ClientCopies {
    private val wire = AgentWire()
    private val marks = CacheMarks()

    /** The kept call of each of [messages] that is a copy of one, by its place among them. */
    fun of(messages: List<JsonObject>, kept: Map<String, KeptCall>): Map<Int, KeptCall> {
        val copies = messages.indices.filter { wire.role(messages[it]) == wire.assistant }
        // Two messages of one content cannot both be the answer the call was made in, and nothing says which one is.
        val same = copies.groupBy { kept[marks.key(wire.content(messages[it]))] }
            .mapNotNull { (call, at) -> call?.let { at.singleOrNull()?.to(it) } }.toMap()
        val found = same.values.mapTo(mutableSetOf()) { it.key }
        val left = kept.values.filterNot { it.key in found }.groupBy { gist(shown(it)) }
        val changed = copies.filterNot(same::containsKey).groupBy { copied(wire.content(messages[it])) }
        return same + changed.mapNotNull { (gist, at) ->
            val call = gist?.let(left::get)?.singleOrNull() ?: return@mapNotNull null
            at.singleOrNull()?.let { it to call }
        }
    }

    /** The provider's messages of [call] as they go back in place of [copy]: without the thinking blocks a client that
     *  holds none of them left out. */
    fun putBack(call: KeptCall, copy: JsonObject): List<JsonObject> {
        if (wire.content(copy).any(wire::isThinking)) return call.messages
        return call.messages.mapNotNull { message ->
            val blocks = wire.content(message)
            val rest = blocks.filterNot(wire::isThinking)
            if (rest.size == blocks.size) message else rest.ifEmpty { null }?.let { wire.message(wire.assistant, it) }
        }
    }

    /** What a client's copy is known by once its content differs. One without calls that kept its thinking is not a
     *  copy with the thinking left out, and is known by nothing. */
    private fun copied(blocks: List<JsonObject>): Gist? =
        gist(blocks)?.takeIf { it.calls.isNotEmpty() || blocks.none(wire::isThinking) }

    /** The blocks of [call] the client was shown: every one but the calls splice answered itself. */
    private fun shown(call: KeptCall): List<JsonObject> {
        val blocks = call.messages.flatMap(wire::content)
        val answered = blocks.mapNotNull(wire::resultFor).toSet() + call.beside.map { it.id }
        return blocks.filter { wire.resultFor(it) == null && !(wire.isCall(it) && wire.callId(it) in answered) }
    }

    private fun gist(blocks: List<JsonObject>): Gist? {
        val calls = blocks.filter(wire::isCall).mapNotNull(wire::callId)
        if (calls.isNotEmpty()) return Gist(calls)
        val text = blocks.mapNotNull { JsonScalars.str(it, "text")?.trim() }.filter(String::isNotEmpty)
        return text.takeIf { it.isNotEmpty() }?.let { Gist(text = it) }
    }

    /** The ids of a message's calls, or the text of one that makes none. */
    private data class Gist(val calls: List<String> = emptyList(), val text: List<String> = emptyList())
}
