package splice.desktop.seatd

import splice.lifecycle.seatd.SeatdDatabaseMove
import splice.lifecycle.seatd.SeatdInstaller.Result
import splice.storage.install.SEATD_PIPE_EXPLANATION
import splice.storage.install.seatdPipeRepository

public object SeatdAdvice {
    public const val SETUP: String = "splice setup --update"
    public const val TO_ADD: String = "Run $SETUP to add it, or SPLICE_SEATD=yes $SETUP in a script."
    public const val CODE_TAB: String = "Without seatd, the Code tab has no live model switching, Gemini, " +
        "sign-in help or peer attachment. Run $SETUP to add seatd"
    public const val WITHOUT: String = "Without seatd, splice session is off and splice launch claude runs only " +
        "in this terminal. $CODE_TAB."

    public val about: String get() = "$SEATD_PIPE_EXPLANATION $seatdPipeRepository"

    /** What to do about a daemon still running a build from before the database changed. */
    public val restart: String
        get() = "back up its database and restart it, then quit and reopen Claude Desktop: ${SeatdDatabaseMove().guide}"

    public fun lines(result: Result): List<String> = when (result) {
        is Result.AlreadyInstalled -> emptyList()
        is Result.Installed -> listOfNotNull(
            "Installed seatd ${result.location.version}.",
            result.daemonNotice,
            result.cleanupNotice,
        )
        is Result.Failed -> listOf(result.message)
    }
}
