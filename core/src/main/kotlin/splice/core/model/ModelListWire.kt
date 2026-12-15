// NEW: 2026-12-15 — a `/v1/models` body both kinds of client read. Anthropic's (Claude Code's gateway discovery, Claude
// Desktop, the Anthropic SDKs, another machine's splice) read a page of `data` rows, each `type: "model"` with an `id`,
// a `display_name` and an RFC 3339 `created_at`, beside `has_more`, `first_id` and `last_id`. OpenAI's (its SDKs, and
// every tool that lists an OpenAI-compatible base URL's models) read `object: "list"` and rows of `object: "model"`
// with an `id`, a Unix `created` and an `owned_by`. No field of one shape is a field of the other, so one body carries
// both and each client reads its own: a list of models is built once, from the one catalog, whoever asks for it.
//
// Until Dec 15, 2026 the door's lists were Anthropic's shape alone, and an OpenAI client pointed at the door read rows
// with no `created` or `owned_by` under a body with no `object`.
package splice.core.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.text.ParsePosition
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoField

public class ModelListWire {
    private val listedSince = Instant.parse(LISTED_SINCE).epochSecond

    /** The seconds an RFC 3339 time can say: its year has four digits. */
    private val writable = Instant.parse(FIRST_WRITABLE).epochSecond..Instant.parse(LAST_WRITABLE).epochSecond

    /** The fields of a row that are what its provider published of the model: when it came out and who owns it. */
    private val publishedFields = setOf("created", "created_at", "owned_by")

    /** [rows], each already a row of both shapes ([row]), as one page of a list: [hasMore] says more rows follow. */
    public fun page(rows: List<JsonObject>, hasMore: Boolean = false): JsonObject = buildJsonObject {
        put("object", LIST_KIND)
        put("data", JsonArray(rows))
        put("has_more", hasMore)
        put("first_id", rows.firstOrNull()?.get("id") ?: JsonNull)
        put("last_id", rows.lastOrNull()?.get("id") ?: JsonNull)
    }

    /** [fields] as a row both shapes read. What kind of thing the row is (`type`, `object`) is the shape's own word, so
     *  it is said whatever [fields] said. When the model came out and who owns it are facts a provider may have
     *  published: its own `created`, `created_at` and `owned_by` stand, and only one it left out, or wrote in a type
     *  its shape does not allow, is filled. A date it published in one shape is the same instant in the other, so an
     *  Anthropic client and an OpenAI client read one date for the model; only a row with no date in either says
     *  [LISTED_SINCE]. A missing owner is [owner], the provider that serves it. */
    public fun row(fields: JsonObject, owner: String): JsonObject = buildJsonObject {
        fields.forEach { (key, value) -> put(key, value) }
        put("type", MODEL_KIND)
        put("object", MODEL_KIND)
        val unix = number(fields["created"])
        val stamped = text(fields["created_at"])
        val seconds = unix?.takeIf { it in writable } ?: stamped?.let(::secondsOf) ?: listedSince
        if (unix == null) put("created", seconds)
        if (stamped == null) put("created_at", Instant.ofEpochSecond(seconds).toString())
        if (text(fields["owned_by"]) == null) put("owned_by", owner)
    }

    /** Of [source], a provider's own row of a model, what a list built from fields of its own (a picker's) keeps for
     *  [row]: when the model came out and who owns it. */
    public fun published(source: JsonObject?): JsonObject =
        JsonObject(source.orEmpty().filterKeys(publishedFields::contains))

    private fun number(value: JsonElement?): Long? = (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    private fun text(value: JsonElement?): String? =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

    /** The Unix seconds of [stamped], an RFC 3339 time; null when it is not one. */
    private fun secondsOf(stamped: String): Long? {
        val read = ParsePosition(0)
        val parsed = DateTimeFormatter.ISO_INSTANT.parseUnresolved(stamped, read) ?: return null
        if (read.index != stamped.length || !parsed.isSupported(ChronoField.INSTANT_SECONDS)) return null
        return parsed.getLong(ChronoField.INSTANT_SECONDS).takeIf { it in writable }
    }
}

// What a row whose provider published no date says in both shapes: a fixed placeholder, never a model's release.
// Anthropic's shape asks for an RFC 3339 time and OpenAI's for Unix seconds, and no client reads either to choose a
// model.
private const val LISTED_SINCE = "2026-11-19T00:00:00Z"

// The first and last second whose RFC 3339 spelling has a four-digit year.
private const val FIRST_WRITABLE = "0000-01-01T00:00:00Z"
private const val LAST_WRITABLE = "9999-12-31T23:59:59Z"

// What a list and each row in it are, in both shapes' words.
private const val LIST_KIND = "list"
private const val MODEL_KIND = "model"
