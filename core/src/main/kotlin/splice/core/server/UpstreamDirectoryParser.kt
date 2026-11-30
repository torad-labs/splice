package splice.core.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.topology.UpstreamConfig
import splice.core.topology.UpstreamRules
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars

/** Result of parsing an external upstream directory payload (`[server.upstreams.<provider>]`). */
public sealed class UpstreamDirectoryParse {
    public data class Parsed(val upstreams: List<UpstreamConfig>) : UpstreamDirectoryParse()

    public data class Failed(val reason: String) : UpstreamDirectoryParse()
}

/** Parses an external upstream directory in either JSON shape:
 *  - array: `[{"name": "gpu-1", "url": "http://10.0.0.21:8080/v1"}]`
 *  - object: `{"upstreams": [{"name": "gpu-1", "url": "http://10.0.0.21:8080/v1"}]}`
 *  with optional `health_path` on each entry. Never echoes untrusted source text in error diagnoses. */
public object UpstreamDirectoryParser {
    public fun parse(output: String): UpstreamDirectoryParse {
        val text = output.removePrefix("\uFEFF").trim()
        val root = if (text.isEmpty()) null else parseJson(text)
        return when {
            text.isEmpty() -> UpstreamDirectoryParse.Failed("upstream list is empty")
            root == null -> UpstreamDirectoryParse.Failed("upstream list is not valid JSON")
            else -> arrayFrom(root)?.let(::decodeEntries)
                ?: UpstreamDirectoryParse.Failed("expected a JSON array or an object with an \"upstreams\" array")
        }
    }

    private fun parseJson(text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("upstream_directory.parse_json", failure)
        null
    }

    private fun arrayFrom(root: JsonElement): JsonArray? = when (root) {
        is JsonArray -> root
        is JsonObject -> root["upstreams"] as? JsonArray
        is JsonPrimitive -> null
    }

    private fun decodeEntries(entries: JsonArray): UpstreamDirectoryParse {
        val seen = HashSet<String>()
        val decoded = ArrayList<UpstreamConfig>(entries.size)
        for (item in entries) {
            val failure = appendEntry(item, seen, decoded)
            if (failure != null) return UpstreamDirectoryParse.Failed(failure)
        }
        return UpstreamDirectoryParse.Parsed(decoded)
    }

    private fun appendEntry(
        item: JsonElement,
        seen: MutableSet<String>,
        decoded: MutableList<UpstreamConfig>,
    ): String? {
        val obj = item as? JsonObject ?: return "each upstream entry must be a JSON object"
        return when (val entry = decodeEntry(obj)) {
            is EntryResult.Invalid -> entry.reason
            is EntryResult.Valid -> if (seen.add(entry.config.name)) {
                decoded += entry.config
                null
            } else {
                "upstream list contains duplicate server names"
            }
        }
    }

    private fun decodeEntry(obj: JsonObject): EntryResult {
        val name = JsonScalars.strIfString(obj["name"])
        val url = JsonScalars.strIfString(obj["url"])
        return when {
            !UpstreamRules.validName(name) -> EntryResult.Invalid("upstream entry is missing a valid name")
            !UpstreamRules.validUrl(url) -> EntryResult.Invalid("upstream entry has an invalid http(s) url")
            else -> when (val health = parseHealthPath(obj["health_path"])) {
                HealthResult.Invalid -> EntryResult.Invalid("upstream entry has an invalid health_path")
                is HealthResult.Valid -> EntryResult.Valid(UpstreamConfig(name, url, health.path))
            }
        }
    }

    private fun parseHealthPath(raw: JsonElement?): HealthResult = when (raw) {
        null, JsonNull -> HealthResult.Valid(null)
        is JsonPrimitive -> JsonScalars.strIfString(raw)
            .takeIf(UpstreamRules::validHealthPath)
            ?.let(HealthResult::Valid)
            ?: HealthResult.Invalid
        is JsonArray, is JsonObject -> HealthResult.Invalid
    }

    private sealed class EntryResult {
        data class Valid(val config: UpstreamConfig) : EntryResult()

        data class Invalid(val reason: String) : EntryResult()
    }

    private sealed class HealthResult {
        data class Valid(val path: String?) : HealthResult()

        data object Invalid : HealthResult()
    }
}
