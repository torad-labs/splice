// NEW: Dec 29, 2026 — how a start that never registered ends, the same for a team member (TeamStart) and for the
// manager (ManagerLaunch): what its screen last showed, read before its terminal is closed and forgotten.
package splice.sessions.http.teams

import splice.core.session.SessionPane
import splice.core.util.Cancellables

/** What a pane said as it ended. */
internal data class EndedPane(
    /** The bottom of its screen, blank lines dropped: the question a prompt holds on is the last thing on it. */
    val screen: String,
    /** The end of the refusal's sentence when its terminal would not close, else empty. */
    val closing: String,
)

internal object UnregisteredPane {
    /** Closes [pane], opened under [session], and forgets it. */
    fun end(driving: SessionDriver, session: String, pane: SessionPane): EndedPane {
        val screen = Cancellables.runCatchingCleanup { driving.terminal.screen(pane) }
            .fold(
                { it.lines().filter(String::isNotBlank).takeLast(SCREEN_TAIL_LINES).joinToString("\n") },
                { "(the screen could not be read: ${it.message})" },
            )
        val closing = Cancellables.runCatchingCleanup { driving.terminal.close(pane) }
            .fold({ "" }, { "; its terminal would not close: ${it.message}" })
        driving.panes.forget(session)
        return EndedPane(screen, closing)
    }
}
