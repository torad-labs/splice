package splice.desktop.seatd

import splice.lifecycle.seatd.SeatdInstaller.Result
import splice.storage.install.SEATD_PIPE_EXPLANATION
import splice.storage.install.seatdPipeRepository

public object SeatdAdvice {
    public const val SETUP: String = "splice setup --update"
    public const val DESKTOP: String = "splice desktop on"
    public const val SEATD_INSTALL_QUESTION: String = "Install seatd?"
    public const val WITHOUT: String = "Splice requires seatd. Declining cancels setup."

    public val about: String get() = "$SEATD_PIPE_EXPLANATION $seatdPipeRepository"
    public val how: String get() = "Run `$SETUP` or `$DESKTOP` in a terminal to install it."

    public fun lines(result: Result): List<String> = when (result) {
        is Result.AlreadyInstalled -> emptyList()
        is Result.Installed -> listOfNotNull(
            "Installed seatd ${result.location.version}.",
            result.cleanupNotice,
        )
        is Result.Failed -> listOf(result.message)
    }
}
