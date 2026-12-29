// Normalizes raw JSON MCP entries from Claude Code, Claude Desktop, and Antigravity (agy) into
// Splice's canonical Claude MCP JSON shape, filtering out disabled and circular Splice-hosted entries.
package splice.mcp.harness

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.config.Knob
import splice.core.listen.McpHubPort
import splice.core.mcp.MCP_HEAD_HEADER
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.net.URI
import java.net.URISyntaxException

private const val LOOPBACK_IP = "127.0.0.1"
private const val LOOPBACK_HOST = "localhost"
private const val LOOPBACK_V6 = "::1"
private const val LOOPBACK_V6_BRACKETED = "[::1]"
private val LOOPBACK_HOSTS = setOf(LOOPBACK_IP, LOOPBACK_HOST, LOOPBACK_V6, LOOPBACK_V6_BRACKETED)

// why: RFC 9110 default ports for HTTP and HTTPS, elided when comparing canonical upstream URLs.
private const val HTTP_DEFAULT_PORT = 80

// why: RFC 9110 default port for HTTPS, elided when comparing canonical upstream URLs.
private const val HTTPS_DEFAULT_PORT = 443

private val PEER_MCP_ARGS = listOf("peer", "mcp")
private const val SPLICE_MCP_PATH_PREFIX = "/mcp/"
private const val SPLICE_LAUNCH_HEADER = "X-Splice-Launch"
private const val NORMALIZE_HEADERS = "headers"
private const val NORMALIZE_COMMAND = "command"

/** Converts harness-specific JSON MCP declarations into canonical Splice entries. */
public class McpEntryNormalizer(
    private val splicePorts: Set<Int> = setOf(McpHubPort().resolve(), Knob.CONTROL_PORT.count().toInt()),
) {
    private val urlAuth = McpUrlAuthNormalizer()
    private val strings = McpStringMaps()

    public fun normalize(obj: JsonObject, agyShape: Boolean): JsonObject? {
        if (isDisabled(obj)) return null
        val url = JsonScalars.str(obj, "url")
            ?: if (agyShape) JsonScalars.str(obj, "serverUrl") ?: JsonScalars.str(obj, "httpUrl") else null
        val type = JsonScalars.str(obj, "type")
        val command = JsonScalars.str(obj, NORMALIZE_COMMAND)
        val canonical = when {
            !url.isNullOrBlank() -> normalizeHttp(url, type, obj[NORMALIZE_HEADERS] as? JsonObject)
            !command.isNullOrBlank() -> normalizeStdio(command, obj)
            else -> null
        }
        return canonical?.takeUnless(::isSpliceLoopbackEntry)
    }

    /** Prevents circular self-import of entries Splice itself wrote into agy or Codex. */
    public fun isSpliceLoopbackEntry(entry: JsonObject): Boolean {
        val headers = entry[NORMALIZE_HEADERS] as? JsonObject
        if (hasSpliceHeader(headers)) return true
        val rawUrl = JsonScalars.str(entry, "url")
            ?: JsonScalars.str(entry, "serverUrl")
            ?: JsonScalars.str(entry, "httpUrl")
            ?: return false
        return matchesSpliceLoopbackUrl(rawUrl)
    }

    /** True when [entry] invokes Splice's own `splice peer mcp` stdio bridge. */
    public fun isSplicePeerEntry(entry: JsonObject): Boolean {
        val command = JsonScalars.str(entry, NORMALIZE_COMMAND) ?: return false
        val isSpliceBin = command == "splice" || command.endsWith("/splice") || command.endsWith("\\splice")
        val args = (entry["args"] as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)
        return isSpliceBin && args == PEER_MCP_ARGS
    }

    /** True when an existing agy config entry targets the same HTTP URL or stdio command as Splice's source. */
    public fun matchesSourceTarget(existing: JsonObject, source: JsonObject?): Boolean {
        val existingCanonical = source?.let { normalize(existing, agyShape = true) } ?: return false
        val sourceCanonical = normalize(source, agyShape = false) ?: return false
        return matchesCanonicalTarget(existingCanonical, sourceCanonical)
    }

    private fun matchesCanonicalTarget(existing: JsonObject, source: JsonObject): Boolean {
        val existingUrl = JsonScalars.str(existing, "url")
        val sourceUrl = JsonScalars.str(source, "url")
        return when {
            existingUrl != null && sourceUrl != null ->
                canonicalHttpTarget(existingUrl) == canonicalHttpTarget(sourceUrl)
            isSplicePeerEntry(existing) && isSplicePeerEntry(source) -> true
            else -> stdioTarget(existing)?.let { it == stdioTarget(source) } == true
        }
    }

    private fun canonicalHttpTarget(rawUrl: String): String = try {
        val uri = URI(rawUrl)
        val scheme = uri.scheme?.lowercase().orEmpty()
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val query = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        "$scheme://${canonicalAuthority(uri, scheme)}$path$query"
    } catch (failure: URISyntaxException) {
        HandledFailures.record("mcp_entry_normalizer.canonical_url", failure)
        rawUrl.trimEnd('/')
    }

    /** Java's URI finds no host in a name such as `a_b`; such an authority counts as written, or all of them would be
     *  one target. */
    private fun canonicalAuthority(uri: URI, scheme: String): String {
        val host = uri.host?.lowercase() ?: return uri.rawAuthority.orEmpty()
        val port = uri.port.takeUnless { isDefaultPort(scheme, it) }?.let { ":$it" }.orEmpty()
        return (if (host in LOOPBACK_HOSTS) LOOPBACK_IP else host) + port
    }

    private fun isDefaultPort(scheme: String, port: Int): Boolean =
        port == -1 || (scheme == "http" && port == HTTP_DEFAULT_PORT) ||
            (scheme == "https" && port == HTTPS_DEFAULT_PORT)

    private fun stdioTarget(canonical: JsonObject): Pair<String, List<String>>? {
        val command = JsonScalars.str(canonical, NORMALIZE_COMMAND)?.takeIf { it.isNotBlank() } ?: return null
        val args = (canonical["args"] as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)
        return command to args
    }

    private fun hasSpliceHeader(headers: JsonObject?): Boolean {
        if (headers == null) return false
        return headers.keys.any { key ->
            key.equals(MCP_HEAD_HEADER, ignoreCase = true) || key.equals(SPLICE_LAUNCH_HEADER, ignoreCase = true)
        }
    }

    private fun matchesSpliceLoopbackUrl(rawUrl: String): Boolean = try {
        val uri = URI(rawUrl)
        val host = uri.host?.lowercase()
        val loopback = host in LOOPBACK_HOSTS
        val onSplicePort = uri.port in splicePorts
        loopback && onSplicePort && uri.path.orEmpty().startsWith(SPLICE_MCP_PATH_PREFIX)
    } catch (failure: URISyntaxException) {
        HandledFailures.record("mcp_entry_normalizer.parse_url", failure)
        val lower = rawUrl.lowercase()
        splicePorts.any { port ->
            lower.startsWith("http://$LOOPBACK_IP:$port$SPLICE_MCP_PATH_PREFIX") ||
                lower.startsWith("http://$LOOPBACK_HOST:$port$SPLICE_MCP_PATH_PREFIX") ||
                lower.startsWith("http://$LOOPBACK_V6_BRACKETED:$port$SPLICE_MCP_PATH_PREFIX")
        }
    }

    private fun normalizeHttp(url: String, type: String?, headers: JsonObject?): JsonObject {
        val normalized = urlAuth.normalize(url, strings.read(headers))
        return buildJsonObject {
            put("type", if (type == "sse") "sse" else "http")
            put("url", normalized.url)
            if (normalized.headers.isNotEmpty()) {
                putJsonObject(NORMALIZE_HEADERS) { normalized.headers.forEach { (k, v) -> put(k, v) } }
            }
        }
    }

    private fun normalizeStdio(command: String, obj: JsonObject): JsonObject = buildJsonObject {
        put(NORMALIZE_COMMAND, command)
        val args = (obj["args"] as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)
        if (args.isNotEmpty()) {
            put("args", buildJsonArray { args.forEach { add(JsonPrimitive(it)) } })
        }
        JsonScalars.str(obj, "cwd")?.takeIf { it.isNotBlank() }?.let { put("cwd", it) }
        val envMap = strings.read(obj["env"] as? JsonObject)
        if (envMap.isNotEmpty()) {
            putJsonObject("env") { envMap.forEach { (k, v) -> put(k, v) } }
        }
    }

    internal fun isDisabled(obj: JsonObject): Boolean =
        (obj["disabled"] as? JsonPrimitive)?.booleanOrNull == true ||
            (obj["enabled"] as? JsonPrimitive)?.booleanOrNull == false
}
