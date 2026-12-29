package splice.dialect.responses.reasoning

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** Terminal additions require the owned raw exec and every confirmed tail item in delivery order. */
internal class ResponsesNativeTail {
    private val matching = ResponsesNativeMatching()
    private var anchor: JsonObject? = null

    fun seal(call: JsonObject) {
        anchor = call
    }

    fun reconcile(
        output: List<JsonObject>,
        observed: List<JsonObject>?,
        prefix: List<JsonObject>,
    ): NativeTailUpdate? {
        val source = anchor ?: return null
        val at = output.indices.singleOrNull { output[it] == source } ?: return null
        val before = output.take(at).filter {
            JsonScalars.str(it, "type") in setOf(NATIVE_MESSAGE_TYPE, "reasoning")
        }
        return observed?.takeIf { prefixConfirmed(before, prefix) }?.let { prove(output.drop(at + 1), it, at + 1) }
    }

    private fun prove(terminal: List<JsonObject>, observed: List<JsonObject>, offset: Int): NativeTailUpdate? {
        val matched = matches(terminal, observed)
        val added = terminal.mapIndexedNotNull { index, item ->
            if (matched[index] == null) IndexedValue(offset + index, item) else null
        }
        return when {
            matched.filterNotNull() != observed -> null
            terminal.map(matching::identity).distinct().size != terminal.size -> null
            !added.all { encryptedReasoning(it.value) } -> null
            else -> NativeTailUpdate(terminal.mapIndexed { index, item -> matched[index] ?: item }, added)
        }
    }

    private fun prefixConfirmed(terminal: List<JsonObject>, prefix: List<JsonObject>): Boolean {
        val matched = matches(terminal, prefix)
        if (matched.any { it == null }) return false
        val selected = matched.filterNotNull().toHashSet()
        return prefix.filter { it in selected } == matched
    }

    private fun matches(terminal: List<JsonObject>, observed: List<JsonObject>): List<JsonObject?> {
        val known = observed.associateBy(matching::identity)
        val anonymous = matching.anonymous(observed, terminal)
        return terminal.map { candidate ->
            known[matching.identity(candidate)]?.takeIf { it == candidate } ?: anonymous[candidate]
        }
    }

    private fun encryptedReasoning(item: JsonObject): Boolean {
        if (JsonScalars.str(item, "type") != "reasoning") return false
        return JsonScalars.str(item, "id") != null && !JsonScalars.str(item, "encrypted_content").isNullOrEmpty()
    }
}

internal data class NativeTailUpdate(val items: List<JsonObject>, val added: List<IndexedValue<JsonObject>>)
