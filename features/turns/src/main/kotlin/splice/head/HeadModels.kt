// NEW: 2026-12-15 — `GET /v1/models` on a legacy head, in Anthropic's and OpenAI's list shapes at once
// (ModelListWire). Inside the daemon a head reads the published model catalog for its provider (DaemonDesktop.headModels
// -> DoorCatalog.forHead), so its list carries the same provider facts, discovery filter and serving policy as the door
// and the OpenAI route; a standalone head, or one that forwards each caller's own login (outside the door's catalog),
// builds the same dual-shape page from its own live catalog.
package splice.head

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.model.ModelListWire
import splice.core.util.JsonWire
import splice.upstream.Provider

/** The model list a legacy head serves on `GET /v1/models`, read from the daemon's published catalog when its door is
 *  open; null tells the head to answer from its own live catalog in the same dual wire shape. */
public fun interface HeadModels {
    public suspend fun page(): JsonObject?
}

/** Reads the [HeadModels] source assigned to a head before it starts. */
internal fun interface HeadModelsReader {
    fun current(): HeadModels?
}

/** Builds `GET /v1/models` for a legacy head from the published catalog when wired, else from the head's own catalog. */
internal class HeadModelListing(
    private val provider: Provider,
    private val source: HeadModelsReader,
) {
    private val listed = ModelListWire()

    suspend fun json(): String = JsonWire.string(source.current()?.page() ?: fromCatalog())

    private fun fromCatalog(): JsonObject {
        val live = provider.catalog.live()
        val rows = live.models.map { entry ->
            val fields = buildJsonObject {
                listed.published(entry.listed?.listing?.source).forEach { (key, value) -> put(key, value) }
                put("id", live.wrap(entry.id))
                put("display_name", entry.shownName())
                val description = entry.listed?.listing?.description.orEmpty().ifBlank { entry.description }
                if (description.isNotBlank()) put("description", description)
            }
            listed.row(fields, provider.key)
        }
        return listed.page(rows)
    }
}
