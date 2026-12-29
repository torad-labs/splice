// Per-session gather metadata persisted in ModeStore and served on GET /api/modes/gather/last: tracks counts, sizes,
// manifest/doc filenames, and elapsed timing — never secrets or raw workspace file contents.
package splice.modes.gather

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.modes.api.ModeStore

private const val LATEST_KEY = "_latest"

/** why: the store turns every character outside letters, digits, "-" and "_" into "_", so only an id that starts with a
 *  letter or a digit is sure to miss [LATEST_KEY]; any other is kept under this prefix. */
private const val ODD_SESSION_PREFIX = "session-"
private val PLAIN_SESSION = Regex("[A-Za-z0-9].*", RegexOption.DOT_MATCHES_ALL)

/** Summary metadata recorded for one session_start gather invocation. */
internal data class GatherRecord(
    val session: String,
    val project: String,
    val counts: Counts,
    val inventory: Inventory,
    val outcome: String,
) {
    internal data class Counts(
        val briefBytes: Int,
        val filesScanned: Int,
        val matchedFiles: Int,
        val elapsedMs: Long,
    )

    internal data class Inventory(
        val manifestsFound: List<String>,
        val docsFound: List<String>,
    )

    fun toJson(): JsonObject = buildJsonObject {
        put("session", session)
        put("project", project)
        put("brief_bytes", counts.briefBytes)
        put("files_scanned", counts.filesScanned)
        put("matched_files", counts.matchedFiles)
        put("manifests_found", buildJsonArray { inventory.manifestsFound.forEach(::add) })
        put("docs_found", buildJsonArray { inventory.docsFound.forEach(::add) })
        put("elapsed_ms", counts.elapsedMs)
        put("outcome", outcome)
    }
}

/** Reads and writes [GatherRecord] JSON in a mode's [ModeStore]. */
internal class GatherRecords {
    fun save(store: ModeStore, record: GatherRecord) {
        val wire = JsonWire.string(record.toJson())
        if (record.session.isNotBlank()) store.write(keyOf(record.session), wire)
        store.write(LATEST_KEY, wire)
    }

    fun read(store: ModeStore, session: String?): JsonObject? {
        val key = session?.takeIf(String::isNotBlank)?.let(::keyOf) ?: LATEST_KEY
        val raw = store.read(key) ?: return null
        return try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (failure: SerializationException) {
            HandledFailures.record("modes.gather.record.parseJson", failure)
            null
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("modes.gather.record.jsonArgument", failure)
            null
        }
    }

    private fun keyOf(session: String): String =
        if (PLAIN_SESSION.matches(session)) session else ODD_SESSION_PREFIX + session
}
