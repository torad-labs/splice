// NEW: a mode as `GET /api/modes` and `PUT /api/modes/<name>` answer it (modes/README.md): what its folder says, and
// whether it is on, for every head, per head and per caller, with where that value came from: a mode whose manifest's
// `on_for` names a caller is on for that caller while its every-head value is off. An mcp mode says whether its server
// name is taken by one of the person's own MCP servers, which keeps it: the mode is then not served or listed.
package splice.modeshost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.modes.api.FoundMode
import splice.modes.api.ModeCaller
import splice.modes.api.ModeHookWorker
import splice.modes.api.ModeKind
import splice.modes.api.ModeState
import java.util.Locale

private val KNOWN_DISPLAY_NAMES = mapOf(
    "ccdsession" to "Claude Desktop Sessions",
    "tableapp" to "Interactive Tables",
    "visual" to "Visual Stage",
    "gather" to "Context Gatherer",
    "template" to "Door Mod Template",
    "templateapp" to "MCP App Mod Template",
)
private val TEMPLATE_MODES = setOf("template", "templateapp")
private val ACRONYMS = mapOf(
    "mcp" to "MCP",
    "ui" to "UI",
    "api" to "API",
    "ccd" to "CCD",
    "cli" to "CLI",
    "id" to "ID",
    "sql" to "SQL",
    "url" to "URL",
    "http" to "HTTP",
    "sse" to "SSE",
)
private val CAMEL_SPLIT = Regex("([a-z0-9])([A-Z])")
private val WORD_SPLIT = Regex("[_\\-\\s]+")

public class ModeRows(private val modes: DaemonModes) {
    /** `{modes:[...]}`, sorted by name. */
    public fun all(): JsonObject = buildJsonObject {
        put("modes", JsonArray(modes.catalog.modes.sortedBy { it.name }.map(::row)))
    }

    public fun displayName(name: String): String = KNOWN_DISPLAY_NAMES[name] ?: CAMEL_SPLIT
        .replace(name, "$1 $2")
        .split(WORD_SPLIT)
        .filter(String::isNotEmpty)
        .joinToString(" ") { word ->
            val lower = word.lowercase(Locale.ROOT)
            ACRONYMS[lower] ?: lower.replaceFirstChar { ch -> ch.titlecase(Locale.ROOT) }
        }

    public fun row(mode: FoundMode): JsonObject = buildJsonObject {
        val manifest = mode.manifest
        put("name", mode.name)
        put("display_name", displayName(mode.name))
        put("is_template", mode.name in TEMPLATE_MODES)
        if (modes.isExternal(mode)) put("external", true)
        put("summary", manifest.summary)
        put("kind", manifest.kind.wire)
        put("server", manifest.server)
        if (manifest.kind == ModeKind.MCP) put("server_taken", modes.taken(mode))
        put("prompt", mode.prompt != null)
        put("lifecycle_only", mode.lifecycleOnly)
        put("tools", tools(mode))
        put("resources", resources(mode))
        put("hooks", hooks(mode))
        put("callers_off", buildJsonArray { manifest.offer.callersOff.forEach { add(it.wire) } })
        put("on_for", buildJsonArray { manifest.offer.onFor.forEach { add(it.wire) } })
        put("on", state(modes.everyHead(mode), "value"))
        putJsonObject("callers") { ModeCaller.entries.forEach { put(it.wire, state(modes.everyHead(mode, it), "on")) } }
        putJsonObject("heads") { modes.providers.forEach { put(it, state(modes.state(mode, it), "on")) } }
    }

    private fun tools(mode: FoundMode) = buildJsonArray {
        mode.tools.forEach { tool ->
            addJsonObject {
                put("name", tool.name)
                put("offered_as", tool.offeredAs)
                put("description", tool.description)
                tool.meta?.let { put("_meta", it) }
            }
        }
    }

    private fun hooks(mode: FoundMode) = buildJsonArray {
        mode.hooks.forEach { hook ->
            addJsonObject {
                put("moment", hook.moment.wire)
                put("timeout_s", hook.timeoutS)
                put("on_failure", if (hook.failClosed) "closed" else "open")
                put("order", mode.hookOrder)
                when (val worker = hook.worker) {
                    null -> put("worker", "in-process")
                    is ModeHookWorker.Http -> putJsonObject("worker") {
                        put("kind", "http")
                        put("url", worker.url)
                    }
                    is ModeHookWorker.Mcp -> putJsonObject("worker") {
                        put("kind", "mcp")
                        put("server", worker.server)
                        put("tool", worker.tool)
                    }
                }
            }
        }
    }

    private fun resources(mode: FoundMode) = buildJsonArray {
        mode.resources.forEach { resource ->
            addJsonObject {
                put("uri", resource.uri)
                put("name", resource.name)
                put("mimeType", resource.mimeType)
                put("_meta", resource.meta ?: JsonObject(emptyMap()))
            }
        }
    }

    private fun state(state: ModeState, key: String) = buildJsonObject {
        put(key, state.on)
        put("from", state.from.wire)
    }
}
