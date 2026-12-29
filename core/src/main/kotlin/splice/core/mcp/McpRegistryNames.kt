package splice.core.mcp

import splice.core.util.HandledFailures
import java.net.URI
import java.net.URISyntaxException

private const val WIRE_CLAUDE_DESKTOP = "claude-desktop"
private const val WIRE_MANUAL = "manual"

// The scheme and slashes, the authority and the path of a URL that java.net.URI finds no host in.
private val URL_PARTS = Regex("^((?:[A-Za-z][A-Za-z0-9+.-]*:)?//|)([^/]*)(.*)$", RegexOption.DOT_MATCHES_ALL)
private val HOST_AND_PORT = Regex("(?:\\[[^]]*]|[^:]*)(?::\\d*)?")

/** Where a user MCP server definition was imported from. */
public enum class McpImportSource(public val wire: String, public val displayName: String) {
    CLAUDE_CODE(McpHarness.CLAUDE.definition.wire, "Claude Code"),
    CLAUDE_DESKTOP(WIRE_CLAUDE_DESKTOP, "Claude Desktop"),
    AGY(McpHarness.AGY.wire, McpHarness.AGY.displayName),
    CODEX(McpHarness.CODEX.wire, McpHarness.CODEX.displayName),
    MANUAL(WIRE_MANUAL, "Splice"),
}

/** Parsing helpers for harness and source wire names, plus credential-safe URL sanitization. */
public class McpRegistryNames {
    public fun harness(wire: String): McpHarness? {
        val id = wire.trim().lowercase()
        return if (id == WIRE_CLAUDE_DESKTOP) {
            McpHarness.CLAUDE
        } else {
            McpHarness.entries.firstOrNull { it.wire == id || it.definition.wire == id }
        }
    }

    public fun source(wire: String): McpImportSource? = when (wire.trim().lowercase()) {
        McpImportSource.CLAUDE_CODE.wire, McpHarness.CLAUDE.wire -> McpImportSource.CLAUDE_CODE
        WIRE_CLAUDE_DESKTOP, "desktop" -> McpImportSource.CLAUDE_DESKTOP
        McpImportSource.AGY.wire, McpHarness.AGY.definition.wire -> McpImportSource.AGY
        McpImportSource.CODEX.wire -> McpImportSource.CODEX
        WIRE_MANUAL -> McpImportSource.MANUAL
        else -> null
    }

    /** Strips userinfo (`user:pass@`), query parameters, and fragments so URL credentials never leak. */
    public fun redactUrl(raw: String?): String? {
        if (raw == null) return null
        return try {
            val uri = URI(raw)
            if (uri.scheme != null && uri.host != null) {
                URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toString()
            } else {
                fallbackRedact(raw)
            }
        } catch (failure: URISyntaxException) {
            HandledFailures.record("mcp_registry.redact_url_parse", failure)
            fallbackRedact(raw)
        }
    }

    /** Everything through the authority's last `@` is userinfo. An authority that still is no host and port is a
     *  credential cut short by its own `/`, `?` or `#`, so neither it nor the rest is shown. */
    private fun fallbackRedact(raw: String): String {
        val (prefix, authority, path) = checkNotNull(
            URL_PARTS.matchEntire(raw.substringBefore('?').substringBefore('#')),
        ).destructured
        val host = authority.substringAfterLast('@')
        return if (HOST_AND_PORT.matches(host)) "$prefix$host$path" else "$prefix…"
    }
}
