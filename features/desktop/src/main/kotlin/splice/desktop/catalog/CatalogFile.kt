// NEW: 2026-11-20 — the model catalog's file, StatePaths.modelCatalogFile (`model-catalog.json` in splice's state
// folder): the catalog as it was last built, written whenever a daemon start, a sign-in, a sign-out or a provider's
// list changes what it holds.
package splice.desktop.catalog

import kotlinx.serialization.Serializable
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.models.catalog.CatalogModel
import splice.models.catalog.ProviderCatalog
import splice.storage.io.FileStateRecords
import java.io.IOException
import java.nio.file.Path

/** The file's models are also the public catalog. Selector exceptions are private resume state. */
@Serializable
public data class SavedCatalog(
    public val models: List<CatalogModel> = emptyList(),
    public val selectors: Map<String, Map<String, String>> = emptyMap(),
    /** IDs only while a configured provider is signed out. Unlike models, these are never served. */
    public val signedOut: Map<String, List<String>> = emptyMap(),
) {
    /** This catalog as the file holds it: a model's source (its provider's raw row) is transient and never written. */
    public fun written(): SavedCatalog = copy(models = models.map { it.copy(source = null) })

    public fun publishedIds(): Map<String, List<String>> =
        selectors.keys.associateWith { emptyList<String>() } + signedOut + models.groupBy({ it.provider }, { it.id })
}

public class CatalogFile(file: Path, private val log: LogSink) :
    FileStateRecords<SavedCatalog>(file, SavedCatalog.serializer(), SavedCatalog(), "models", log) {
    /** [catalog] kept as the file's content. A disk that refuses it is said in the log, and the catalog is served from
     *  memory all the same. */
    public fun keep(catalog: ProviderCatalog): Unit = keep(SavedCatalog(catalog.models))

    public fun keep(catalog: SavedCatalog) {
        try {
            // A catalog that differs from the file only in its models' sources would rewrite the same bytes: an
            // OpenRouter price tick did, every 15 minutes (discovery audit, Dec 15, 2026).
            update { before -> if (before.written() == catalog.written()) before else catalog }
        } catch (e: IOException) {
            log("[models] the model catalog was not written: ${SafeFailureText.render(e)}\n")
        }
    }
}
