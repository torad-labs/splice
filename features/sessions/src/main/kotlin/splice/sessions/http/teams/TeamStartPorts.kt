// NEW: Oct 10, 2026 — what starting a team member's session needs from the daemon, as ports (split from TeamStart).
package splice.sessions.http.teams

import splice.core.session.SessionPanes
import splice.core.session.SessionTerminal

/** A terminal and the record of which of its panes carries which session: two halves of one capability. */
public data class SessionDriver(val terminal: SessionTerminal, val panes: SessionPanes)

/** The daemon's session driver, read per request: null until one is wired. */
public fun interface TerminalSource {
    public operator fun invoke(): SessionDriver?
}

/** Account pool and equivalent spellings of one explicitly selected gateway model. */
public data class GatewaySelection(
    val booksKey: String,
    private val names: Set<String>,
    private val activeMatch: Boolean?,
) {
    /** Only use the previous model when no live turn identifies the current one. */
    public fun matches(recorded: String?): Boolean = activeMatch ?: (recorded in names)
}

/** What a launch command is, or why it cannot be launched. */
public sealed class StartCommand {
    /** The argv that starts the head's Claude Code, before the flags a member adds. */
    public data class Ready(val argv: List<String>, val gateway: GatewaySelection? = null) : StartCommand()

    /** The sentence the person reads, including the fix when there is one, and [fix] on its own: the command that
     *  makes the head startable, which a page draws to be copied. It used to be cut out of the sentence by the page. */
    public data class Refused(val reason: String, val fix: String? = null) : StartCommand()
}

/** The launch command of a head, by its key. */
public fun interface StartCommands {
    public fun forHead(head: String): StartCommand

    /** Resolve the selected model before ending a session, pinning an account or binding a slot. */
    public suspend fun forSelection(head: String, model: String?, session: String? = null): StartCommand = forHead(head)
}

/** Pins one session to one account of its head's pool; false when the head has no such account. */
public fun interface AccountPins {
    public fun pin(head: String, label: String, session: String): Boolean

    /** Lets go of [session]'s own pin on [head]'s pool, once nothing will run as that session. */
    public fun unpin(head: String, session: String) {}
}

/** Whether a session Claude Code was started with registers itself within [seconds]. */
public fun interface SessionArrival {
    public suspend fun arrived(session: String, seconds: Long): Boolean
}
