// NEW: generated record fields are compared before changed values are encoded.
package splice.codemode.bridge.state

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.modules.SerializersModule
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.core.util.JsonWire

/** One cell's changed encodings and measured field sizes, without visiting unchanged heavy trees. */
internal class CodeModeCellEncoding(
    val snapshot: CodeModeRecordSnapshot,
    prior: CodeModeRecordSnapshot?,
    private val json: Json,
) {
    private val values = RecordFields(json).of(snapshot)
    private val before = prior?.let { RecordFields(json).of(it) }.orEmpty()
    private val encoded = linkedMapOf<String, String>()

    private val changed = values.filter { (name, field) -> field.changed(before[name]) }.keys

    init {
        val sizes = prior?.encodedFieldBytes.orEmpty().toMutableMap()
        values.forEach { (name, field) ->
            if (name in changed || sizes[name] == null) sizes[name] = field.text.bytes()
        }
        snapshot.live.encodedFieldBytes = sizes
        snapshot.live.retainedBytes = 2L + (values.size - 1).coerceAtLeast(0) + values.keys.sumOf { name ->
            JsonWire.byteSize(JsonPrimitive(name)) + 1L + checkNotNull(sizes[name])
        }
    }

    fun patch(): String = buildString {
        append("{\"id\":")
        append(encoded["id"] ?: JsonWire.string(JsonPrimitive(snapshot.id)))
        append(",\"fields\":")
        append(fields(changed))
        append('}')
    }

    fun full(): String = fields(values.keys)

    private fun encoding(name: String): String =
        encoded.getOrPut(name) { checkNotNull(values[name]).text.encode() }

    private fun fields(names: Collection<String>): String = buildString {
        append('{')
        names.forEachIndexed { index, name ->
            if (index != 0) append(',')
            append(JsonPrimitive(name))
            append(':')
            append(encoding(name))
        }
        append('}')
    }

    private class FieldText<T>(
        private val json: Json,
        private val serializer: SerializationStrategy<T>,
        private val value: T,
    ) {
        fun encode(): String = JsonWire.string(json.encodeToJsonElement(serializer, value))

        fun bytes(): Long = JsonWire.byteSize(json.encodeToJsonElement(serializer, value))
    }

    private data class Field<V>(val value: V, val text: FieldText<*>) {
        fun changed(previous: Field<*>?): Boolean {
            if (previous == null) return true
            if (value === previous.value) return false
            return value != previous.value
        }
    }

    /** Generated serialization stops at each top-level field, without visiting heavy child trees. */
    @OptIn(ExperimentalSerializationApi::class)
    private class RecordFields(private val json: Json) : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = json.serializersModule
        private val values = linkedMapOf<String, Field<*>>()
        private var name = ""

        fun of(record: CodeModeRecordSnapshot): Map<String, Field<*>> {
            CodeModeRecordSnapshot.serializer().serialize(this, record)
            return values
        }

        override fun shouldEncodeElementDefault(descriptor: SerialDescriptor, index: Int): Boolean = true

        override fun encodeElement(descriptor: SerialDescriptor, index: Int): Boolean {
            name = descriptor.getElementName(index)
            return true
        }

        override fun encodeNull() {
            values[name] = Field(null, FieldText(json, JsonElement.serializer(), kotlinx.serialization.json.JsonNull))
        }

        // The scalar kinds CodeModeRecordSnapshot reaches. Any other kind falls through to kotlinx's encodeValue,
        // which throws SerializationException, so an unsupported field fails loudly instead of encoding wrong.
        override fun encodeBoolean(value: Boolean) = scalar(value, JsonPrimitive(value))

        override fun encodeInt(value: Int) = scalar(value, JsonPrimitive(value))

        override fun encodeLong(value: Long) = scalar(value, JsonPrimitive(value))

        override fun encodeString(value: String) = scalar(value, JsonPrimitive(value))

        private fun <V : Any> scalar(value: V, primitive: JsonPrimitive) {
            values[name] = Field(value, FieldText(json, JsonElement.serializer(), primitive))
        }

        override fun <T> encodeSerializableValue(serializer: SerializationStrategy<T>, value: T) {
            values[name] = Field(value, FieldText(json, serializer, value))
        }
    }
}
