package splice.desktop.seatd

import splice.lifecycle.seatd.SEATD_OLDEST
import splice.lifecycle.seatd.SeatdInstaller.Result
import splice.lifecycle.seatd.SeatdOldest
import splice.storage.install.SEATD_PIPE_EXPLANATION
import splice.storage.install.seatdPipeRepository
import java.nio.file.Path

public object SeatdAdvice {
    public const val SETUP: String = "splice setup --update"
    public const val DESKTOP: String = "splice desktop on"
    public const val SEATD_INSTALL_QUESTION: String = "Install seatd?"
    public const val WITHOUT: String = "Splice requires seatd. Declining cancels setup."

    public val about: String get() = "$SEATD_PIPE_EXPLANATION $seatdPipeRepository"
    public val how: String get() = "Run `$SETUP` or `$DESKTOP` in a terminal to install it."

    /** What to do about a seatd of the person's own, at [path], from before the oldest splice works with. */
    public fun outdated(path: Path): String =
        "back up its database, then update the seatd at $path to $SEATD_OLDEST or newer: ${SeatdOldest().guide}"

    /** What to do about a daemon still running a build from before it. */
    public val restart: String
        get() = "back up its database and restart it, then quit and reopen Claude Desktop: ${SeatdOldest().guide}"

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
