// Reads and updates Codex `[mcp_servers.<name>]` sections in `config.toml` without pulling a TOML
// dependency into `:app`. Preserves unrelated sections, `[[array_of_tables]]`, non-transport subtables,
// multi-line values, comments, and per-server restriction keys.
package splice.mcp.harness

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.topology.toml.TomlKeys
import splice.core.util.JsonScalars
import splice.topology.toml.TomlEmit
import splice.topology.toml.TomlStatement
import splice.topology.toml.TomlTokens

// why: a Codex MCP subtable header has three dotted segments: mcp_servers.<name>.<subtable>.
private const val SUBTABLE_SEGMENT_COUNT = 3
private const val CODEX_TOML_COMMAND = "command"
private const val CODEX_TOML_URL = "url"
private const val CODEX_TOML_HEADERS = "headers"
private const val CODEX_TOML_HTTP_HEADERS = "http_headers"
private const val CODEX_TOML_ENV = "env"
private const val CODEX_TOML_ENV_VARS = "env_vars"
private const val CODEX_TOML_ENV_HTTP_HEADERS = "env_http_headers"

private val CODEX_FIELD_ORDER = listOf(
    CODEX_TOML_URL,
    CODEX_TOML_COMMAND,
    "args",
    "cwd",
    CODEX_TOML_HTTP_HEADERS,
    CODEX_TOML_ENV,
)
private val CODEX_CORE_TRANSPORT_KEYS = CODEX_FIELD_ORDER.toSet() + CODEX_TOML_HEADERS

private val CODEX_AUTH_ENV_KEYS = setOf("bearer_token_env_var", CODEX_TOML_ENV_HTTP_HEADERS)
private val CODEX_TRANSPORT_SUBTABLES = setOf(CODEX_TOML_HTTP_HEADERS, CODEX_TOML_HEADERS, CODEX_TOML_ENV)

/** Parses and updates `[mcp_servers.<name>]` tables in Codex `config.toml` text. */
internal class CodexMcpTomlCodec {
    private val scan = TomlTokens()
    private val emit = TomlEmit(TomlKeys(TomlKeys.Controls.SHORT))
    private val authPolicy = CodexMcpAuthPolicy()

    /** Reads enabled `[mcp_servers.<name>]` entries into canonical Claude-style MCP JSON objects. */
    public fun parse(tomlText: String): Map<String, JsonObject> {
        val raw = LinkedHashMap<String, MutableServer>()
        var current: SectionTarget? = null
        scan.statements(tomlText).forEach { statement ->
            val boundary = matchSectionBoundary(statement)
            if (boundary != null) {
                current = boundary.target
            } else {
                current?.let { applyKeyValue(it, statement, raw) }
            }
        }
        val out = LinkedHashMap<String, JsonObject>()
        raw.forEach { (name, srv) ->
            if (!srv.disabled) srv.toCanonicalJson()?.let { out[name] = it }
        }
        return out
    }

    /** Replaces or appends `[mcp_servers.<name>]` blocks for [entries], preserving unrelated TOML verbatim. */
    public fun upsert(existing: String, entries: Map<String, JsonObject>): String {
        if (entries.isEmpty()) return existing
        val statements = scan.statements(existing)
        val existingUrls = existingUrls(statements)
        val preserved = extractNonTransportLines(statements, entries, existingUrls)
        val filtered = stripTargetSections(statements, entries, existingUrls).trimEnd('\r', '\n')
        val newline = if (existing.substringBefore('\n').endsWith('\r')) "\r\n" else "\n"
        val blocks = entries.entries.sortedBy { it.key }.map { (name, entry) ->
            renderServerBlock(name, entry, preserved[name].orEmpty()).replace("\r\n", "\n").replace("\n", newline)
        }
        return buildString {
            if (filtered.isNotEmpty()) {
                append(filtered)
                append(newline).append(newline)
            }
            append(blocks.joinToString(newline + newline))
            append(newline)
        }
    }

    private fun existingUrls(statements: List<TomlStatement>): Map<String, String> {
        val urls = LinkedHashMap<String, String>()
        var activeName: String? = null
        statements.forEach { statement ->
            val boundary = matchSectionBoundary(statement)
            val name = activeName
            when {
                boundary != null -> activeName = boundary.target?.takeIf { it.subtable == null }?.name
                name != null && statement.key == CODEX_TOML_URL ->
                    scan.parseScalarString(statement.value)?.takeIf(String::isNotBlank)?.let { urls[name] = it }
            }
        }
        return urls
    }

    private fun extractNonTransportLines(
        statements: List<TomlStatement>,
        entries: Map<String, JsonObject>,
        existingUrls: Map<String, String>,
    ): Map<String, List<String>> {
        val kept = LinkedHashMap<String, MutableList<String>>()
        var activeName: String? = null
        var inSubtable = false
        statements.forEach { statement ->
            val boundary = matchSectionBoundary(statement)
            if (boundary != null) {
                activeName = boundary.target?.name?.takeIf { it in entries }
                inSubtable = boundary.target?.subtable != null
            } else {
                val targetName = activeName
                val inMain = targetName != null && !inSubtable
                val comment = statement.original.trimStart().startsWith("#")
                val keep = comment ||
                    shouldPreserveLine(statement.topKey, existingUrls[targetName], entries[targetName])
                if (inMain && keep) {
                    kept.getOrPut(checkNotNull(targetName)) { mutableListOf() }.add(statement.original.trim())
                }
            }
        }
        return kept
    }

    private fun shouldPreserveLine(topKey: String?, existingUrl: String?, replacement: JsonObject?): Boolean {
        if (topKey == null) return false
        val replacesAuth = authPolicy.replacesAuth(existingUrl, replacement)
        val replacesEnvVars = replacement?.get(CODEX_TOML_URL) != null || replacement?.get(CODEX_TOML_ENV_VARS) != null
        val dropped = topKey in CODEX_CORE_TRANSPORT_KEYS ||
            (replacesAuth && topKey in CODEX_AUTH_ENV_KEYS) ||
            (replacesEnvVars && topKey == CODEX_TOML_ENV_VARS)
        return !dropped
    }

    private fun stripTargetSections(
        statements: List<TomlStatement>,
        entries: Map<String, JsonObject>,
        existingUrls: Map<String, String>,
    ): String {
        var skipping = false
        return statements.filter { statement ->
            matchSectionBoundary(statement)?.let { boundary ->
                skipping = shouldStripSection(boundary.target, entries, existingUrls)
            }
            !skipping
        }.joinToString("\n") { it.original }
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

    private fun matchSectionBoundary(statement: TomlStatement): SectionBoundary? {
        val path = statement.header ?: return null
        return SectionBoundary(if (statement.arrayTable) null else parseSectionTarget(path))
    }

    private fun renderServerBlock(name: String, entry: JsonObject, preservedLines: List<String>): String = buildString {
        append("[mcp_servers.").append(emit.key(name)).append("]\n")
        for (field in CODEX_FIELD_ORDER) {
            val value = when (field) {
                "args" -> (entry[field] as? JsonArray)?.let { args ->
                    JsonArray(args.mapNotNull(JsonScalars::str).map(::JsonPrimitive))
                }
                CODEX_TOML_HTTP_HEADERS, CODEX_TOML_ENV -> stringMap(entry[field] as? JsonObject)
                else -> JsonScalars.str(entry, field)?.let(::JsonPrimitive)
            }
            if (value != null) append(emit.line(listOf(field), value))
        }
        preservedLines.forEach { append(it).append("\n") }
    }.trimEnd()

    private fun stringMap(obj: JsonObject?): JsonObject? = obj?.let {
        buildJsonObject {
            for ((key, value) in obj.toSortedMap()) JsonScalars.str(value)?.let { put(key, it) }
        }.takeIf { it.isNotEmpty() }
    }

    private fun applyKeyValue(
        target: SectionTarget,
        statement: TomlStatement,
        raw: MutableMap<String, MutableServer>,
    ) {
        val key = statement.key ?: return
        val value = statement.value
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

    private fun parseSectionTarget(segments: List<String>): SectionTarget? {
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
