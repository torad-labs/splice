// NEW: failure-handling slice 4. The settings splice saved in its state folder's config.json, read whole and cleared
// one key at a time. ConfigService reads only the keys it knows, so a key it no longer knows stays in the file and
// nothing reads it; boot names such a key when it belonged to a retired knob, and the fix session clears it here.
package splice.storage.config

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The saved settings in [file], as ConfigService writes them: one JSON object of knob keys. */
public class SavedSettings(private val file: Path) {
    /** Every key the file holds, known or not. None when the file is absent or holds no JSON object; ConfigService
     *  reports a file it cannot read itself. */
    public fun keys(): Set<String> = text()?.let(::parse)?.keys.orEmpty()

    /** [key] removed from the file, the rest kept as saved, and the file written whole and owner-only as ConfigService
     *  writes it, under the lock ConfigService saves under, so neither loses the other's change. False when the file
     *  does not hold [key], or a program that takes no lock changed it meanwhile; nothing is written then. */
    public fun clear(key: String): Boolean = TopologyFileLock.held(file) {
        val before = text()
        val rest = before?.let(::parse)?.takeIf { key in it }?.minus(key)
        if (rest == null || text() != before) return@held false
        SecureFile.writeAtomic0600(file, Json.encodeToString(JsonObject.serializer(), JsonObject(rest)) + "\n")
        true
    }

    private fun text(): String? {
        if (!Files.exists(file)) return null
        return try {
            Files.readString(file)
        } catch (failure: IOException) {
            HandledFailures.record("saved_settings.read", failure)
            null
        }
    }

    private fun parse(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (failure: SerializationException) {
        HandledFailures.record("saved_settings.parse", failure)
        null
    }
}
