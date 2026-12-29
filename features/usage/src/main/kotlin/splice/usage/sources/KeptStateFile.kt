// The one reading of the state a head's hourly totals keep across restarts, beside its live request log.
package splice.usage.sources

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** State kept at [path]. A missing or unreadable file keeps nothing, and its owner works the answer out again.
 *  [owner] names the state in the log. */
internal class KeptStateFile<T>(
    private val path: Path,
    private val serializer: KSerializer<T>,
    private val owner: String,
) {
    fun load(): T? {
        if (!Files.exists(path)) return null
        return try {
            SpliceJson.ignoreUnknown.decodeFromString(serializer, Files.readString(path))
        } catch (failure: IOException) {
            HandledFailures.record("$owner.load_io", failure)
            null
        } catch (failure: SerializationException) {
            HandledFailures.record("$owner.load_serialization", failure)
            null
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("$owner.load_invalid", failure)
            null
        }
    }
}

/** A path kept as its text. Text that names no path fails the decode of the file that holds it. */
internal object PathText : KSerializer<Path> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("splice.PathText", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): Path = Path.of(decoder.decodeString())

    override fun serialize(encoder: Encoder, value: Path) {
        encoder.encodeString(value.toString())
    }
}
