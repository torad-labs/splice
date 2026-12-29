// NEW: heap weights for already-materialized JSON owners, independent of their wire encoding.
package splice.core.memory

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// why: reserve conservative object and map-entry overhead in addition to each UTF-16 payload.
private const val JSON_OWNER_BYTES = 64L

// why: array elements retain a reference and allocation slack separately from their child graph.
private const val JSON_REFERENCE_BYTES = 16L

/** Conservative object, map-entry, reference and UTF-16 payload weights, not JVM live-byte measurements. */
public object HeapJson {
    /** Walks an explicit stack: opaque client JSON may nest deeper than a thread's call stack. */
    public fun bytes(value: JsonElement): Long {
        var total = 0L
        val pending = ArrayDeque(listOf(value))
        while (pending.isNotEmpty()) {
            val next = pending.removeLast()
            total = add(total, own(next))
            when (next) {
                is JsonPrimitive -> Unit
                is JsonArray -> pending.addAll(next)
                is JsonObject -> pending.addAll(next.values)
            }
        }
        return total
    }

    /** What [element] holds itself, without the elements inside it. */
    private fun own(element: JsonElement): Long = when (element) {
        is JsonPrimitive -> text(element.content)
        is JsonArray -> JSON_OWNER_BYTES + element.size * JSON_REFERENCE_BYTES
        is JsonObject -> element.keys.fold(JSON_OWNER_BYTES) { total, key ->
            add(total, add(JSON_OWNER_BYTES, text(key)))
        }
    }

    public fun text(value: CharSequence): Long = JSON_OWNER_BYTES + value.length * 2L

    public fun add(left: Long, right: Long): Long =
        if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
}
