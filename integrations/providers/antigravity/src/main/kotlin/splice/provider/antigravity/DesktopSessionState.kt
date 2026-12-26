package splice.provider.antigravity

import kotlinx.serialization.json.JsonObject

/** Mutable state of one Desktop session: its ACP children, active turn, transcript look and turn counters. */
internal class DesktopSessionState(initialUsage: JsonObject) {
    val prompts = HashSet<Long>()

    @Volatile var parts: DesktopParts? = null
    var turn: AgyTurn? = null
    var questions: AgyQuestions? = null
    var session: AgySession? = null
    var unusable: String? = null

    /** What the next turn says in the conversation before agy's own answer. */
    var notice: String? = null
    var opened = false
    var look: SessionLook? = null
    var startedAt = 0L
    var usage: JsonObject = initialUsage
    var stop: String? = null
    var window = AGY_WINDOW
    var used = 0L
    var pendingHandoff: PreparedHandoff? = null
    var peersClosed = false
    var announced: SessionLook? = null
    var agyCommands: List<AgyCommand>? = null
    var switchingOut: Boolean = false
}
