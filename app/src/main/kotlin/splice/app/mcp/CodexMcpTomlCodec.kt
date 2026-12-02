// Reads and updates Codex `[mcp_servers.<name>]` sections in `config.toml` without pulling a TOML
// dependency into `:app`. Preserves unrelated sections, `[[array_of_tables]]`, non-transport subtables,
// multi-line values, comments, and per-server restriction keys.
package splice.app.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.util.JsonScalars

// why: a Codex MCP subtable header has three dotted segments: mcp_servers.<name>.<subtable>.
private const val SUBTABLE_SEGMENT_COUNT = 3
private const val CODEX_TOML_COMMAND = "command"
private const val CODEX_TOML_URL = "url"
private const val CODEX_TOML_HEADERS = "headers"
private const val CODEX_TOML_HTTP_HEADERS = "http_headers"
private const val CODEX_TOML_ENV = "env"
private const val CODEX_TOML_ENV_VARS = "env_vars"
private const val CODEX_TOML_ENV_HTTP_HEADERS = "env_http_headers"

private val CODEX_CORE_TRANSPORT_KEYS = setOf(
    CODEX_TOML_COMMAND,
    "args",
    CODEX_TOML_ENV,
    "cwd",
    "url",
    CODEX_TOML_HEADERS,
    CODEX_TOML_HTTP_HEADERS,
)

private val CODEX_AUTH_ENV_KEYS = setOf("bearer_token_env_var", CODEX_TOML_ENV_HTTP_HEADERS)
private val CODEX_TRANSPORT_SUBTABLES = setOf(CODEX_TOML_HTTP_HEADERS, CODEX_TOML_HEADERS, CODEX_TOML_ENV)

/** Parses and updates `[mcp_servers.<name>]` tables in Codex `config.toml` text. */
internal class CodexMcpTomlCodec {
    private val scan = CodexMcpTomlScan()
    private val authPolicy = CodexMcpAuthPolicy()

    /** Reads enabled `[mcp_servers.<name>]` entries into canonical Claude-style MCP JSON objects. */
    fun parse(tomlText: String): Map<String, JsonObject> {
        val raw = LinkedHashMap<String, MutableServer>()
        var current: SectionTarget? = null
        scan.joinMultilineValues(tomlText.lines()).forEach { rawLine ->
            val stripped = scan.stripComment(rawLine).trim()
            if (stripped.isEmpty()) return@forEach
            val boundary = matchSectionBoundary(stripped)
            if (boundary != null) {
                current = boundary.target
            } else {
                current?.let { applyKeyValue(it, stripped, raw) }
            }
        }
        val out = LinkedHashMap<String, JsonObject>()
        raw.forEach { (name, srv) ->
            if (!srv.disabled) srv.toCanonicalJson()?.let { out[name] = it }
        }
        return out
    }

    /** Replaces or appends `[mcp_servers.<name>]` blocks for [entries], preserving unrelated TOML verbatim. */
    fun upsert(existing: String, entries: Map<String, JsonObject>): String {
        if (entries.isEmpty()) return existing
        val existingUrls = existingUrls(existing)
        val preserved = extractNonTransportLines(existing, entries, existingUrls)
        val filtered = stripTargetSections(existing, entries, existingUrls).trimEnd()
        val blocks = entries.entries.sortedBy { it.key }.map { (name, entry) ->
            renderServerBlock(name, entry, preserved[name].orEmpty())
        }
        return buildString {
            if (filtered.isNotEmpty()) {
                append(filtered)
                append("\n\n")
            }
            append(blocks.joinToString("\n\n"))
            append("\n")
        }
    }

    private fun existingUrls(text: String): Map<String, String> {
        val urls = LinkedHashMap<String, String>()
        var activeName: String? = null
        scan.joinMultilineValues(text.lines()).forEach { rawLine ->
            val stripped = scan.stripComment(rawLine).trim()
            val boundary = if (stripped.isEmpty()) null else matchSectionBoundary(stripped)
            val name = activeName
            when {
                boundary != null -> activeName = boundary.target?.takeIf { it.subtable == null }?.name
                name != null && stripped.isNotEmpty() -> authPolicy.tomlUrl(scan, stripped)?.let { urls[name] = it }
            }
        }
        return urls
    }

    private fun extractNonTransportLines(
        text: String,
        entries: Map<String, JsonObject>,
        existingUrls: Map<String, String>,
    ): Map<String, List<String>> {
        val kept = LinkedHashMap<String, MutableList<String>>()
        var activeName: String? = null
        var inSubtable = false
        scan.joinMultilineValues(text.lines()).forEach { line ->
            val trimmed = scan.stripComment(line).trim()
            val boundary = matchSectionBoundary(trimmed)
            if (boundary != null) {
                activeName = boundary.target?.name?.takeIf { it in entries }
                inSubtable = boundary.target?.subtable != null
            } else {
                val targetName = activeName
                val inMain = targetName != null && !inSubtable
                if (inMain && shouldPreserveLine(trimmed, existingUrls[targetName], entries[targetName])) {
                    kept.getOrPut(checkNotNull(targetName)) { mutableListOf() }.add(line.trim())
                }
            }
        }
        return kept
    }

    private fun shouldPreserveLine(trimmed: String, existingUrl: String?, replacement: JsonObject?): Boolean {
        val eq = scan.indexOfTopLevel(trimmed, '=')
        if (eq <= 0) return false
        val topKey = scan.splitDottedPath(trimmed.substring(0, eq).trim()).firstOrNull().orEmpty()
        val replacesAuth = authPolicy.replacesAuth(existingUrl, replacement)
        val replacesEnvVars = replacement?.get(CODEX_TOML_URL) != null || replacement?.get(CODEX_TOML_ENV_VARS) != null
        val dropped = topKey in CODEX_CORE_TRANSPORT_KEYS ||
            (replacesAuth && topKey in CODEX_AUTH_ENV_KEYS) ||
            (replacesEnvVars && topKey == CODEX_TOML_ENV_VARS)
        return !dropped
    }

    private fun stripTargetSections(
        text: String,
        entries: Map<String, JsonObject>,
        existingUrls: Map<String, String>,
    ): String {
        val out = mutableListOf<String>()
        val tracker = TomlMultilineTracker()
        var skipping = false
        text.lines().forEach { line ->
            if (tracker.active) {
                tracker.advanceLine(line)
            } else {
                val trimmed = scan.stripComment(line).trim()
                val boundary = matchSectionBoundary(trimmed)
                if (boundary != null) {
                    skipping = shouldStripSection(boundary.target, entries, existingUrls)
                } else if ('=' in trimmed) {
                    tracker.advanceLine(line)
                }
            }
            if (!skipping) out.add(line)
        }
        return out.joinToString("\n")
    }

    private fun shouldStripSection(
        target: SectionTarget?,
        entries: Map<String, JsonObject>,
        existingUrls: Map<String, String>,
    ): Boolean {
        if (target == null || target.name !in entries) return false
        val sub = target.subtable
        val dropEnvHeaders = sub == CODEX_TOML_ENV_HTTP_HEADERS &&
            authPolicy.replacesAuth(existingUrls[target.name], entries[target.name])
        return sub == null || sub in CODEX_TRANSPORT_SUBTABLES || dropEnvHeaders
    }

    private fun matchSectionBoundary(trimmed: String): SectionBoundary? {
        val header = TomlHeaderParser().parse(trimmed) ?: return null
        return if (header.isArrayTable) SectionBoundary(null) else SectionBoundary(parseSectionTarget(header.path))
    }

    private fun renderServerBlock(name: String, entry: JsonObject, preservedLines: List<String>): String = buildString {
        append("[mcp_servers.")
        append(scan.formatKey(name))
        append("]\n")
        JsonScalars.str(entry, "url")?.let { url ->
            append("url = ")
            append(scan.quoteString(url))
            append("\n")
        }
        JsonScalars.str(entry, CODEX_TOML_COMMAND)?.let { cmd ->
            append("command = ")
            append(scan.quoteString(cmd))
            append("\n")
        }
        (entry["args"] as? JsonArray)?.mapNotNull(JsonScalars::str)?.let { args ->
            append("args = [")
            append(args.joinToString(", ", transform = scan::quoteString))
            append("]\n")
        }
        JsonScalars.str(entry, "cwd")?.let { cwd ->
            append("cwd = ")
            append(scan.quoteString(cwd))
            append("\n")
        }
        renderStringMap(CODEX_TOML_HTTP_HEADERS, entry[CODEX_TOML_HTTP_HEADERS] as? JsonObject)
            ?.let { append(it).append("\n") }
        renderStringMap(CODEX_TOML_ENV, entry[CODEX_TOML_ENV] as? JsonObject)?.let { append(it).append("\n") }
        preservedLines.forEach { append(it).append("\n") }
    }.trimEnd()

    private fun renderStringMap(field: String, obj: JsonObject?): String? {
        if (obj == null || obj.isEmpty()) return null
        val pairs = obj.entries.sortedBy { it.key }.mapNotNull { (k, v) ->
            JsonScalars.str(v)?.let { "${scan.formatKey(k)} = ${scan.quoteString(it)}" }
        }
        return if (pairs.isEmpty()) null else "$field = { ${pairs.joinToString(", ")} }"
    }

    private fun applyKeyValue(target: SectionTarget, line: String, raw: MutableMap<String, MutableServer>) {
        val eq = scan.indexOfTopLevel(line, '=')
        if (eq <= 0) return
        val key = scan.unquoteKey(line.substring(0, eq).trim())
        val value = line.substring(eq + 1).trim()
        val server = raw.getOrPut(target.name) { MutableServer() }
        when (target.subtable) {
            null -> applyMainField(server, key, value)
            CODEX_TOML_HTTP_HEADERS, CODEX_TOML_HEADERS ->
                scan.parseScalarString(value)?.let { server.headers[key] = it }
            CODEX_TOML_ENV -> scan.parseScalarString(value)?.let { server.env[key] = it }
            else -> Unit
        }
    }

    private fun applyMainField(server: MutableServer, key: String, value: String) {
        when (key) {
            "enabled" -> if (value == "false") server.disabled = true
            "url" -> server.url = scan.parseScalarString(value)
            CODEX_TOML_COMMAND -> server.command = scan.parseScalarString(value)
            "cwd" -> server.cwd = scan.parseScalarString(value)
            else -> applyStructuredField(server, key, value)
        }
    }

    private fun applyStructuredField(server: MutableServer, key: String, value: String) {
        when (key) {
            "args" -> server.args = scan.parseStringArray(value)
            CODEX_TOML_HTTP_HEADERS, CODEX_TOML_HEADERS -> server.headers.putAll(scan.parseInlineTable(value))
            CODEX_TOML_ENV -> server.env.putAll(scan.parseInlineTable(value))
            else -> Unit
        }
    }

    private fun parseSectionTarget(header: String): SectionTarget? {
        val segments = scan.splitDottedPath(header)
        val valid = segments.size in 2..SUBTABLE_SEGMENT_COUNT &&
            segments[0] == "mcp_servers" &&
            segments[1].isNotBlank()
        return if (!valid) {
            null
        } else {
            SectionTarget(segments[1], segments.getOrNull(2))
        }
    }

    private data class SectionTarget(val name: String, val subtable: String?)

    private data class SectionBoundary(val target: SectionTarget?)

    private class MutableServer {
        var disabled: Boolean = false
        var url: String? = null
        var command: String? = null
        var cwd: String? = null
        var args: List<String> = emptyList()
        val headers: LinkedHashMap<String, String> = LinkedHashMap()
        val env: LinkedHashMap<String, String> = LinkedHashMap()

        fun toCanonicalJson(): JsonObject? {
            val currentUrl = url?.takeIf { it.isNotBlank() }
            val currentCommand = command?.takeIf { it.isNotBlank() }
            return when {
                currentUrl != null -> toHttpJson(currentUrl)
                currentCommand != null -> toStdioJson(currentCommand)
                else -> null
            }
        }

        private fun toHttpJson(currentUrl: String): JsonObject = buildJsonObject {
            put("type", "http")
            put("url", currentUrl)
            if (headers.isNotEmpty()) {
                putJsonObject(CODEX_TOML_HEADERS) { headers.forEach { (k, v) -> put(k, v) } }
            }
        }

        private fun toStdioJson(currentCommand: String): JsonObject = buildJsonObject {
            put(CODEX_TOML_COMMAND, currentCommand)
            if (args.isNotEmpty()) {
                put("args", buildJsonArray { args.forEach { add(JsonPrimitive(it)) } })
            }
            cwd?.takeIf { it.isNotBlank() }?.let { put("cwd", it) }
            if (env.isNotEmpty()) {
                putJsonObject(CODEX_TOML_ENV) { env.forEach { (k, v) -> put(k, v) } }
            }
        }
    }
}
