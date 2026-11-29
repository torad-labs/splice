// Single source for recognizing Claude Code's auto-mode security review request across turn building
// (AutoModeReview) and door routing (DesktopDoor / TeamDoor).
package splice.core.wire

import kotlinx.serialization.json.JsonObject

/** Recognizes Claude Code's auto-mode security monitor requests from their system prompt opening. */
public object AutoModeReviewMarker {
    /** Opening sentence of Claude Code's auto-mode security monitor policy (verbatim from 2.1.325+). */
    public const val OPENING: String = "You are a security monitor for autonomous AI coding agents."

    /** Whether [system] opens with Claude Code's auto-mode security monitor policy. */
    public fun matchesSystemText(system: String?): Boolean =
        system?.trimStart()?.startsWith(OPENING) == true

    /** Whether a raw Anthropic Messages [request] body carries Claude Code's auto-mode review system prompt. */
    public fun matchesRequest(request: JsonObject): Boolean =
        matchesSystemText(SystemTextSerializer.extract(request[SYSTEM_FIELD]))

    private const val SYSTEM_FIELD = "system"
}
