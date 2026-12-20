package splice.app.peer

import splice.core.mcp.McpHarness
import splice.core.topology.PEER_NAME_PATTERN

internal const val DEFAULT_ATTACH_PREFIX = "peer"
internal const val DESKTOP_PEER_BRIDGE = "seatd-pipe"
internal val agyBridgeOwner: Map<String, String> = mapOf(McpHarness.AGY.wire to DESKTOP_PEER_BRIDGE)

// why: peer names follow PEER_NAME_PATTERN (1 letter + up to 31 alnum/dash = 32 chars total).
internal const val MAX_ATTACH_NAME_LEN = 32

/** Builds a valid peer name matching [PEER_NAME_PATTERN] from [prefix] and [suffix]. */
internal class PeerAttachNames {
    private val pattern = Regex(PEER_NAME_PATTERN)
    private val nonAllowed = Regex("[^a-z0-9-]+")
    private val multiDash = Regex("-+")

    fun build(prefix: String, suffix: String): String {
        val cleanPrefix = sanitize(prefix).trim('-').trimStart { !it.isLetter() }.ifEmpty { DEFAULT_ATTACH_PREFIX }
        val cleanSuffix = sanitize(suffix).trim('-')
        val combined = if (cleanSuffix.isEmpty()) cleanPrefix else "$cleanPrefix-$cleanSuffix"
        val trimmed = combined.take(MAX_ATTACH_NAME_LEN).trimEnd('-')
        return if (pattern.matches(trimmed)) trimmed else "$DEFAULT_ATTACH_PREFIX-${ProcessHandle.current().pid()}"
    }

    fun sanitize(raw: String): String =
        raw.lowercase().replace(nonAllowed, "-").replace(multiDash, "-").trim('-')
}
