// Shared Server-Sent Events (SSE) wire framing constants and pure formatters.
//
// Framing only: transport disconnect probes, application-level heartbeats, relay keepalives, and revocation feeds
// each carry distinct liveness and protocol semantics and keep their own loops.
package splice.http

/** Standard SSE wire framing constants shared across event streams. */
public object SseFraming {
    /** Blank line terminating one SSE frame (`\n\n`). */
    public const val FRAME_SUFFIX: String = "\n\n"

    /** SSE comment keepalive frame for relay and revocation streams (`: keepalive\n\n`). */
    public const val KEEPALIVE_COMMENT: String = ": keepalive\n\n"

    /** SSE comment ping frame for live and turn transport disconnect probes (`: ping\n\n`). */
    public const val PING_COMMENT: String = ": ping\n\n"
}

/** Pure SSE wire frame formatters; callers own their own stream loops and heartbeat semantics. */
public class SseFrameFormat {
    /** Formats one SSE comment frame (`: <text>\n\n`). */
    public fun comment(text: String): String = ": $text${SseFraming.FRAME_SUFFIX}"

    /** Formats one named SSE event frame (`event: <name>\ndata: <data>\n\n`). */
    public fun event(name: String, data: String): String = "event: $name\ndata: $data${SseFraming.FRAME_SUFFIX}"
}
