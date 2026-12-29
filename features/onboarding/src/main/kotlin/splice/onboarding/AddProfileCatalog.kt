// Built-in provider profiles `splice add` knows, as DATA: wire dialect, auth kind, base URL, and vendor quirks.
// Built-in cloud providers discover their models live from their API — never hardcoded here. Only `local` and custom
// `api-key` endpoints accept/prompt manual `[[providers.*.models]]` rows. The rows live in add-profiles.json so a
// profile is edited as configuration, not as a Kotlin literal; prices come from published-rates.tsv, never from here.
package splice.onboarding

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Shared with AddProfiles.kt across the 2026-09-16 split. */
internal const val API_KEY = "api-key"

private const val PROFILES_RESOURCE = "/add-profiles.json"

// why a profile's block_allowlist is not read from its vendor's documentation: DeepSeek's compatibility table says what
// is supported, which is not what is rejected, and reading one as the other dropped every image and document until
// 2026-09-16. The list is the endpoint's own: POST an unknown block type and it answers `unknown variant X, expected
// one of ...`, naming each it accepts. Ask it again rather than edit the list from the docs.

/** The vendor rows, one per auth-kind/dialect pair. A class rather than a top-level val so the
 *  catalogue has a name the wizard and `splice add` both reach for. */
internal class AddProfileCatalog {

    val rows: List<AddProfile> = load().map { profile(it) }

    private fun load(): List<JsonObject> {
        val stream = checkNotNull(javaClass.getResourceAsStream(PROFILES_RESOURCE)) { "missing $PROFILES_RESOURCE" }
        return stream.bufferedReader().use { Json.parseToJsonElement(it.readText()) }.jsonArray
            .map { it.jsonObject }
    }

    private fun profile(row: JsonObject): AddProfile {
        val authKind = required(row, "auth_kind")
        return AddProfile(
            name = required(row, "name"),
            baseUrl = text(row["base_url"]),
            provider = AddProviderSpec(
                dialect = required(row, "dialect"),
                authKind = authKind,
                requiresKey = flag(row, "requires_key") ?: (authKind == API_KEY),
                extra = strings(row["extra"]),
            ),
            head = AddHeadSpec(
                key = text(row["head_key"]) ?: error("$PROFILES_RESOURCE: profile names no head_key"),
            ),
            labels = AddLabels(summary = required(row, "summary")),
            policy = AddModelPolicy(
                listAuthoritative = flag(row, "list_authoritative") ?: true,
                clientRoster = flag(row, "client_roster") ?: false,
                discoverModels = flag(row, "discover_models") ?: false,
            ),
            models = emptyList(),
        )
    }

    private fun required(row: JsonObject, key: String): String =
        text(row[key])?.takeIf(String::isNotEmpty) ?: error("$PROFILES_RESOURCE: profile names no $key")

    private fun text(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun flag(row: JsonObject, key: String): Boolean? = (row[key] as? JsonPrimitive)?.booleanOrNull

    private fun strings(element: JsonElement?): List<String> =
        (element as? JsonArray).orEmpty().mapNotNull(::text)
}
