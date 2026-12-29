// NEW: how `splice session` says that seatd is missing or refused, the same for each of its verbs.
package splice.sessions.command.seat

import splice.core.terminal.TerminalOutput

/** Each problem said on [err], and the exit code it ends the command with. */
internal class SeatdProblems(private val err: TerminalOutput) {
    fun missing(): Int {
        err.line("splice session: $SEATD_MISSING_MESSAGE")
        return 1
    }

    fun failed(reply: SeatdReply.Failed): Int {
        err.line("splice session: ${reply.reason}")
        return if (reply.exitCode == 0) 1 else reply.exitCode
    }
}
