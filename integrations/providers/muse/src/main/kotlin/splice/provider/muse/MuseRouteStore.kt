// NEW: narrow persistent store port for Muse gateway route moves.
package splice.provider.muse

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Persistent moves of Muse gateway routes: one conversation key -> route UUID. */
internal interface MuseRouteStore {
    public fun load(): LinkedHashMap<String, String>
    public fun save(moves: Map<String, String>)
}

/** The JSON file store beside the head's state (the default). */
internal class MuseRouteFileStore(
    private val file: Path?,
    private val log: LogSink,
) : MuseRouteStore {
    override fun load(): LinkedHashMap<String, String> {
        val kept = LinkedHashMap<String, String>()
        val path = file ?: return kept
        val text = Cancellables.runCatchingCancellable { Files.readString(path) }
            .onFailure { t ->
                // No file yet is a head whose conversations never moved.
                if (t !is NoSuchFileException) {
                    val why = SafeFailureText.render(t)
                    log("[muse] could not read the gateway route moves at $path ($why); $FIRST_ROUTES")
                }
            }
            .getOrNull()
        val saved = text?.let { JsonScalars.objectOrNull(museJson, it) }
        if (text != null && saved == null) {
            log("[muse] the gateway route moves at $path are not a JSON object; $FIRST_ROUTES")
        }
        saved?.forEach { (conversation, route) ->
            JsonScalars.strIfString(route).takeIf(String::isNotBlank)?.let { kept[conversation] = it }
        }
        return kept
    }

    override fun save(moves: Map<String, String>) {
        val path = file ?: return
        val json = buildJsonObject {
            moves.forEach { (conversation, route) -> put(conversation, JsonPrimitive(route)) }
        }
        // CREDENTIAL-WRITE-EXEMPT[2026-10-26]: route moves by conversation key, a file only splice writes or reads.
        val failed = Cancellables.runCatchingBestEffort { SecureFile.writeAtomic0600(path, JsonWire.string(json)) }
            .exceptionOrNull() ?: return
        val why = SafeFailureText.render(failed)
        log("[muse] could not save the gateway route moves at $path ($why); they hold until a restart")
    }
}

// why: what a head whose saved moves cannot be read does instead, said in each log line about it.
private const val FIRST_ROUTES = "every conversation starts on its first route"
