package splice.core.client

import splice.core.perf.LivenessProbe
import splice.core.pool.PREFERRED_UPSTREAM_HEADER
import splice.core.turn.ASKED_MODEL_HEADER
import splice.core.turn.GATHERS_FOR_HEADER
import splice.core.turn.SERVED_NOTICE_HEADER
import splice.core.turn.SERVED_TURN_HEADER
import splice.core.turn.TURN_DOOR_HEADER

/** Private local headers never cross a provider boundary. */
public object LocalLaunchHeaders {
    /** The daemon-local session id a local launch sends on native chat requests. */
    public const val SPLICE_SESSION: String = "x-splice-session-id"

    private const val LANE_PREFIX: String = "x-splice-lane-"

    /** The `x-splice-*` protocol headers splice itself reads or emits across a boundary. Any other name in
     *  splice's namespace belongs to a mode and stays local. */
    private val publicHeaders: Set<String> = setOf(
        CLIENT_WALL_HEADER,
        NO_HOLD_HEADER,
        SPLICE_CLIENT_HEADER,
        SPLICE_WRAPPER_HEADER,
        LAUNCH_PROOF_HEADER,
        CLIENT_WINDOW_HEADER,
        LivenessProbe.PROBE_HEADER_NAME,
        PREFERRED_UPSTREAM_HEADER,
        TURN_DOOR_HEADER,
        SERVED_TURN_HEADER,
        SERVED_NOTICE_HEADER,
        GATHERS_FOR_HEADER,
        ASKED_MODEL_HEADER,
        "x-splice-desktop",
        "x-splice-on-behalf-of",
        "x-splice-read-pending",
        "x-splice-upstream-body",
        "x-splice-upstream-timing",
    )

    /** Every `x-splice-*` name outside splice's public protocol headers is splice-local: consumed here or by a mode,
     *  never forwarded upstream. */
    public fun privateHeader(name: String): Boolean {
        val lower = name.lowercase()
        if (!lower.startsWith("x-splice-")) return false
        return lower !in publicHeaders && !lower.startsWith(LANE_PREFIX)
    }

    /** Local headers a mode's turn observer may see: splice's own and Claude Code's session and subagent ids. */
    public fun lifecycleHeader(name: String): Boolean = name.startsWith("x-splice-", ignoreCase = true) ||
        name.equals(SESSION_HEADER, true) || name.equals(AGENT_HEADER, true) ||
        name.equals(PARENT_AGENT_HEADER, true)

    private val credentialHeaders: Set<String> = setOf(
        "authorization",
        "proxy-authorization",
        "x-api-key",
        "cookie",
        "set-cookie",
    )

    /** Whether [name] may be surfaced to a mode's turn observer (default lifecycle headers plus any
     *  non-credential header matching [extraPrefixes]). */
    public fun observedHeader(name: String, extraPrefixes: Set<String> = emptySet()): Boolean {
        val lower = name.lowercase()
        if (lower in credentialHeaders) return false
        if (lifecycleHeader(name)) return true
        return extraPrefixes.any { prefix -> prefix.isNotEmpty() && lower.startsWith(prefix.lowercase()) }
    }
}
