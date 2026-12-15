// NEW: 2026-11-20 — the model catalog's file, StatePaths.modelCatalogFile (`model-catalog.json` in splice's state
// folder): the catalog as it was last built, written again at every daemon start/restart and whenever a sign-in, a
// sign-out or a provider's list changes it.
package splice.app.desktop.catalog

import kotlinx.serialization.Serializable
import splice.app.desktop.record.StateRecords
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.models.catalog.CatalogModel
import splice.models.catalog.ProviderCatalog
import java.io.IOException
import java.nio.file.Path

/** The file's models are also the public catalog. Selector exceptions are private resume state. */
@Serializable
internal data class SavedCatalog(
    val models: List<CatalogModel> = emptyList(),
    val selectors: Map<String, Map<String, String>> = emptyMap(),
    /** IDs only while a configured provider is signed out. Unlike models, these are never served. */
    val signedOut: Map<String, List<String>> = emptyMap(),
) {
    /** This catalog as the file holds it: a model's source (its provider's raw row) is transient and never written. */
    fun written(): SavedCatalog = copy(models = models.map { it.copy(source = null) })

    fun publishedIds(): Map<String, List<String>> =
        selectors.keys.associateWith { emptyList<String>() } + signedOut + models.groupBy({ it.provider }, { it.id })
}

internal class CatalogFile(file: Path, private val log: LogSink) :
    StateRecords<SavedCatalog>(file, SavedCatalog.serializer(), SavedCatalog(), "models", log) {
    /** [catalog] kept as the file's content. A disk that refuses it is said in the log, and the catalog is served from
     *  memory all the same. */
    fun keep(catalog: ProviderCatalog) = keep(SavedCatalog(catalog.models))

    fun keep(catalog: SavedCatalog) {
        try {
            // A catalog that differs from the file only in its models' sources would rewrite the same bytes: an
            // OpenRouter price tick did, every 15 minutes (discovery audit, Dec 15, 2026).
            update { before -> if (before.written() == catalog.written()) before else catalog }
        } catch (e: IOException) {
            log("[models] the model catalog was not written: ${SafeFailureText.render(e)}\n")
        }
    }
}
