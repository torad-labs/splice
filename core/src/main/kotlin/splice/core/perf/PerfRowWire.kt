package splice.core.perf

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars

/** The persisted session prefix used to join perf rows, project tags and team history. */
public const val SESSION_TAG_CHARS: Int = 8

/** The JSONL contract, independent of a parser or a reader's projection. Marks and counters are open-ended. */
public object PerfRowWire {
    public const val TS: String = "ts"
    public const val LAYERS: String = "layers"
    public const val HELD_MS: String = "held_ms"
    public const val CAPABILITY_TEXT_CHARS: String = "capability_text_chars"

    public enum class Text(public val key: String) {
        MODEL("model"),
        OUTCOME("outcome"),
        SESSION("session"),
        SESSION_ID("session_id"),
        RESPONSE_ID("response_message_id"),
        MESSAGES_HASH("messages_hash"),
        AGENT_ID("agent_id"),
        PARENT_AGENT_ID("parent_agent_id"),
        DOOR("door"),
        WORKED_FOR("worked_for"),
        TRACE("turn"),
        REQUEST("turn_id"),
        CAUSE("cause"),
        PROVIDER_MESSAGE("provider_message"),
        HELD_ON("held_on"),
        SKIPPED("capability_skipped"),
        FAILED("capability_failed"),
        ACCOUNT("account"),
        ;

        public fun put(row: JsonObjectBuilder, value: String?) {
            row.put(key, value)
        }

        /** A torn multi-byte sequence isn't a usable identity. An empty string is distinct from absence. */
        public fun read(row: JsonObject): String? = clean(JsonScalars.str(row, key))

        /** Status-line and session readers require a string, not a number coerced into a session tag. */
        public fun string(row: JsonObject): String? =
            (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.let { clean(it.content) }
    }

    public enum class Flag(public val key: String) {
        COMPACT("compact"),
        CAPTURE("capture"),
        CACHE_COLD("cache_cold"),
        UNPLACED("capability_unplaced"),
        ;

        public fun put(row: JsonObjectBuilder, value: Boolean) {
            row.put(key, value)
        }
    }

    private val texts = Text.entries.associateBy(Text::key)
    private val flags = Flag.entries.associateBy(Flag::key)

    private fun clean(value: String?): String? = value?.takeUnless { '�' in it }

    /** Fixed-size scratch, not retained by a completed row. Neither parser needs to buffer unknown scalar values. */
    public class Header {
        private val text = arrayOfNulls<String>(Text.entries.size)
        private val flag = arrayOfNulls<Boolean>(Flag.entries.size)

        /** The pre-window baseline alone can use a legacy quoted count; it is not a numeric field. */
        public var drops: Long? = null
            private set

        public operator fun get(field: Text): String? = text[field.ordinal]

        public operator fun get(field: Flag): Boolean? = flag[field.ordinal]

        /** Streaming readers can skip the contents of every other non-numeric scalar. */
        public fun consumesText(key: String): Boolean = key in texts || key in flags || key == PerfKeys.ASYNC_IO_DROPS

        public fun accept(key: String, value: String?) {
            if (key == PerfKeys.ASYNC_IO_DROPS) drops = parseSignedLong(value)
            val field = texts[key]
            if (field != null) {
                text[field.ordinal] = clean(value)
            } else {
                flags[key]?.let { flag[it.ordinal] = value?.toBooleanStrictOrNull() }
            }
        }

        /** Legacy scalar coercion, without materializing the text of every streamed integer. */
        public fun acceptNumber(key: String, value: Long) {
            if (key == PerfKeys.ASYNC_IO_DROPS) drops = value
            texts[key]?.let { text[it.ordinal] = value.toString() }
        }
    }

    public fun header(row: JsonObject): Header = Header().apply {
        row.forEach { (key, value) -> accept(key, JsonScalars.str(value)) }
    }

    /** Only unquoted numbers belong in the numeric bag. Digit-only identifiers are still text. */
    public fun number(value: JsonElement?): Long? =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.let(::legacyNumber)

    /** Legacy scalar reads (notably the drops baseline) also accept a quoted integer. */
    public fun legacyNumber(value: JsonElement?): Long? {
        val scalar = value as? JsonPrimitive ?: return null
        return parseSignedLong(scalar.content)
    }

    private fun parseSignedLong(text: String?): Long? {
        val first = text?.firstOrNull() ?: return null
        return if (first == '-' || first in '0'..'9') text.toLongOrNull() else null
    }

    public inline fun forEachNumber(row: JsonObject, accept: (String, Long) -> Unit) {
        row.forEach { (name, value) -> number(value)?.let { accept(name, it) } }
    }

    public fun numbers(row: JsonObject): Map<String, Long> = buildMap {
        forEachNumber(row) { name, value -> put(name, value) }
    }
}
