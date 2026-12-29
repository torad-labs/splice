// NEW: V4-122 — the ONE width an upstream error is quoted at, in core so every module that renders
// a failure can reach it.
// The ws, turn-telemetry and upstream surfaces are read TOGETHER when a turn fails, so one message
// must appear at one length on all of them.
//
// WIDTH CHOSEN: 200, the gateway's value, and NOT because it is larger. TurnTelemetry's ERR_SNIPPET
// is what FailureText.kt and TurnKnownEnd.kt use to build text the CLIENT can see, and those bytes
// are pinned by the oracle replay; unifying on 160 would have moved a wire contract to tidy a
// constant.
package splice.core.util

/** How much of an upstream error is quoted into a log line or a rendered failure message. */
public const val ERR_SNIPPET: Int = 200
