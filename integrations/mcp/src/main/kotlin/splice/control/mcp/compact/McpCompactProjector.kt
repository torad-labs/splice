// Always-on budgeted MCP tool projection for clients with tight tool-declaration budgets (such as `agy`):
// small servers stay directly callable with capped descriptions, while larger servers fold into a two-tool
// facade (`call_tool` + `describe_tool`) backed by the cached full upstream catalog.
package splice.control.mcp.compact

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.util.JsonScalars

internal const val COMPACT_DISPATCH_TOOL = "call_tool"
internal const val COMPACT_DESCRIBE_TOOL = "describe_tool"
private const val COMPACT_DESC_FIELD = "description"

// why: up to 6 small tools stay directly callable without adding a dispatcher hop.
private const val COMPACT_MAX_EAGER_TOOLS = 6

// why: matches seatd-pipe's per-tool description budget so eager tools do not starve agy's 20k token cap.
private const val COMPACT_MAX_TOOL_DESC_CHARS = 320

// why: keeps any single unfolded server under ~1k tokens of serialized tool declarations.
private const val COMPACT_MAX_EAGER_BYTES = 4_000

// why: bounds the comma-separated catalog preview inside `call_tool`'s description.
private const val COMPACT_MAX_CATALOG_LIST_CHARS = 1_200

/** Result of projecting a server's upstream `tools/list` into a budgeted declaration set. */
internal data class ProjectedTools(
    val folded: Boolean,
    val tools: JsonArray,
    val catalog: Map<String, JsonObject>,
)

/** Validated dispatch payload extracted from a `call_tool` invocation. */
internal data class UnwrappedToolCall(
    val toolName: String,
    val arguments: JsonObject,
)

/** Pure projector transforming an upstream MCP `tools` array into a budgeted declaration set. */
internal class McpCompactProjector {
    private val json = Json { encodeDefaults = false }

    fun project(serverName: String, rawTools: JsonArray): ProjectedTools {
        val catalog = LinkedHashMap<String, JsonObject>()
        val trimmedList = mutableListOf<JsonObject>()
        rawTools.forEach { elem ->
            val obj = elem as? JsonObject ?: return@forEach
            val name = JsonScalars.str(obj, "name")?.takeIf(String::isNotBlank) ?: return@forEach
            catalog[name] = obj
            trimmedList += trimTool(obj)
        }
        val trimmed = JsonArray(trimmedList)
        return if (trimmed.size <= COMPACT_MAX_EAGER_TOOLS && serializedBytes(trimmed) <= COMPACT_MAX_EAGER_BYTES) {
            ProjectedTools(folded = false, tools = trimmed, catalog = catalog)
        } else {
            val foldedTools = JsonArray(
                listOf(
                    buildDispatchTool(serverName, catalog.keys.toList()),
                    buildDescribeTool(serverName),
                ),
            )
            ProjectedTools(folded = true, tools = foldedTools, catalog = catalog)
        }
    }

    private fun serializedBytes(tools: JsonArray): Int =
        json.encodeToString(JsonArray.serializer(), tools).toByteArray(Charsets.UTF_8).size

    /** The call [params] wrap, or null when they name no tool or give it arguments that are no object. */
    internal fun unwrapCallTool(params: JsonObject): UnwrappedToolCall? {
        val args = params["arguments"] as? JsonObject ?: return null
        val toolName = JsonScalars.str(args, "tool")?.takeIf(String::isNotBlank) ?: return null
        val innerArgs = args["arguments"] ?: JsonObject(emptyMap())
        return if (innerArgs is JsonObject) UnwrappedToolCall(toolName, innerArgs) else null
    }

    internal fun describeToolResult(
        serverName: String,
        toolName: String?,
        catalog: Map<String, JsonObject>,
    ): JsonObject {
        val spec = toolName?.let(catalog::get)
        return if (spec != null) {
            textResult(json.encodeToString(JsonObject.serializer(), spec), isError = false)
        } else {
            unknownToolResult(serverName, toolName, catalog)
        }
    }

    internal fun unknownToolResult(
        serverName: String,
        toolName: String?,
        catalog: Map<String, JsonObject>,
    ): JsonObject {
        val available = catalogSummary(catalog.keys.toList())
        return textResult(
            "Unknown tool '${toolName.orEmpty()}' on $serverName. Available tools: $available",
            isError = true,
        )
    }

    private fun trimTool(tool: JsonObject): JsonObject {
        val desc = JsonScalars.str(tool, COMPACT_DESC_FIELD)
        if (desc == null || desc.length <= COMPACT_MAX_TOOL_DESC_CHARS) return tool
        val clipped = desc.take(COMPACT_MAX_TOOL_DESC_CHARS - 1).trimEnd() + "…"
        return buildJsonObject {
            tool.forEach { (k, v) ->
                if (k == COMPACT_DESC_FIELD) put(k, clipped) else put(k, v)
            }
        }
    }

    private fun buildDispatchTool(serverName: String, names: List<String>): JsonObject = buildJsonObject {
        put("name", COMPACT_DISPATCH_TOOL)
        put(
            COMPACT_DESC_FIELD,
            "Call one of $serverName's ${names.size} tools (use $COMPACT_DESCRIBE_TOOL first for exact schema): " +
                catalogSummary(names),
        )
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("tool") {
                    put("type", "string")
                    put(COMPACT_DESC_FIELD, "Exact tool name on $serverName")
                }
                putJsonObject("arguments") {
                    put("type", "object")
                    put(COMPACT_DESC_FIELD, "JSON arguments object for the target tool")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("tool")) }
        }
    }

    private fun buildDescribeTool(serverName: String): JsonObject = buildJsonObject {
        put("name", COMPACT_DESCRIBE_TOOL)
        put(COMPACT_DESC_FIELD, "Return the full description and inputSchema for one tool on $serverName.")
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("tool") {
                    put("type", "string")
                    put(COMPACT_DESC_FIELD, "Exact tool name on $serverName")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("tool")) }
        }
    }

    private fun catalogSummary(names: List<String>): String {
        if (names.isEmpty()) return "(none)"
        val out = StringBuilder()
        var included = 0
        for (name in names) {
            val sep = if (included == 0) "" else ", "
            if (out.length + sep.length + name.length > COMPACT_MAX_CATALOG_LIST_CHARS) break
            out.append(sep).append(name)
            included += 1
        }
        val remaining = names.size - included
        if (remaining > 0) out.append(" (+$remaining more)")
        return out.toString()
    }

    private fun textResult(text: String, isError: Boolean): JsonObject = buildJsonObject {
        put("isError", isError)
        put(
            "content",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", text)
                    },
                )
            },
        )
    }
}
