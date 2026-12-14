package splice.head.wire

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

// Ordinary token deltas keep their wire bytes; only a large visible update needs subdivision.
private const val SPLIT_DELTA_CHARS = 256

// why: four 32-character slices per 16 ms tick spread a small batch at about 8,000 characters a second.
private const val SLICE_CHARS = 32

// why: a very large provider frame must not expand into an unbounded number of protocol frames.
private const val MAX_DELTA_SLICES = 256
private const val VISIBLE_DELTA_EVENT = "event: content_block_delta\n"

/** Renders one sliced text/thinking chunk back into a complete Anthropic SSE delta frame. */
internal fun interface DeltaSliceRenderer {
    operator fun invoke(chunk: String): String
}

/** Keeps one original payload (or hand-built delta metadata) and renders its next slice only when released. */
internal class VisibleDeltaSlices private constructor(
    private val value: String,
    private val renderSlice: DeltaSliceRenderer,
) {
    private var offset = 0
    private val sliceChars = maxOf(SLICE_CHARS, (value.length + MAX_DELTA_SLICES - 1) / MAX_DELTA_SLICES)

    /** Upper bound on remaining slices; a surrogate pair may make a slice one UTF-16 unit wider. */
    val remaining: Int get() = (value.length - offset + sliceChars - 1) / sliceChars

    fun next(): String {
        var end = minOf(value.length, offset + sliceChars)
        if (end < value.length && Character.isSurrogatePair(value[end - 1], value[end])) end++
        return frame(end).also { offset = end }
    }

    /** A stopped pacer drains just its unread suffix, so already delivered content cannot repeat. */
    fun remainder(): String = frame(value.length)

    private fun frame(end: Int): String = renderSlice(value.substring(offset, end))

    internal class Builder {
        private val escaper = JsonStringEscaper()

        fun fromPayload(payload: JsonObject, delta: JsonObject, field: String, value: String): VisibleDeltaSlices =
            VisibleDeltaSlices(value) { chunk ->
                val part = JsonObject(delta + (field to JsonPrimitive(chunk)))
                val data = JsonWire.string(JsonObject(payload + ("delta" to part)))
                "${VISIBLE_DELTA_EVENT}data: $data\n\n"
            }

        fun direct(blockIndex: Int, deltaType: String, field: String, value: String): VisibleDeltaSlices =
            VisibleDeltaSlices(value) { chunk ->
                buildString(chunk.length + SLICE_OVERHEAD_CHARS) {
                    append(VISIBLE_DELTA_EVENT)
                    append("data: {\"type\":\"content_block_delta\",\"index\":")
                    append(blockIndex)
                    append(",\"delta\":{\"type\":\"")
                    append(deltaType)
                    append("\",\"")
                    append(field)
                    append("\":\"")
                    escaper.appendJsonEscaped(this, chunk)
                    append("\"}}\n\n")
                }
            }
    }
}

// why: room for the fixed SSE event/JSON wrapper around a direct delta slice without resizing.
private const val SLICE_OVERHEAD_CHARS = 96

internal object VisibleDeltaSplitter {
    private val builder = VisibleDeltaSlices.Builder()

    fun split(frame: String, facts: DeltaFacts? = null): VisibleDeltaSlices? {
        val value = facts?.value
        return when {
            value != null && value.length <= SPLIT_DELTA_CHARS -> null
            value != null -> directSlices(facts, value) ?: opaqueSlices(frame)
            else -> opaqueSlices(frame)
        }
    }

    private fun directSlices(facts: DeltaFacts, value: String): VisibleDeltaSlices? =
        facts.blockIndex?.let { blockIndex ->
            val deltaType = facts.deltaType
            val field = facts.field
            if (deltaType != null && field != null) builder.direct(blockIndex, deltaType, field, value) else null
        }

    private fun opaqueSlices(frame: String): VisibleDeltaSlices? {
        if (frame.length <= SPLIT_DELTA_CHARS || !frame.startsWith(VISIBLE_DELTA_EVENT)) return null
        val payload = JsonScalars.objectOrNull(Json, frame.substringAfter("data:", "")) ?: return null
        return slices(payload)
    }

    private fun slices(payload: JsonObject): VisibleDeltaSlices? {
        val delta = payload["delta"] as? JsonObject ?: return null
        val field = when (JsonScalars.str(delta, "type")) {
            "text_delta" -> "text"
            "thinking_delta" -> "thinking"
            else -> null
        }
        return field?.let { key ->
            JsonScalars.str(delta, key)?.takeIf { it.length > SPLIT_DELTA_CHARS }?.let { value ->
                builder.fromPayload(payload, delta, key, value)
            }
        }
    }
}
