// NEW: the `seatd` program `splice session` and `splice launch claude` run: the one this machine runs (SeatdOnMachine).
package splice.app.cli.session

import splice.core.util.EnvReader
import splice.storage.install.SeatdOnMachine
import java.nio.file.Path

internal const val SEATD_BINARY_NAME: String = "seatd"

internal const val SEATD_MISSING_MESSAGE: String =
    "seatd is not installed; run 'splice setup --update' or 'splice desktop on' to install it"

internal interface SeatdLocator {
    fun find(): Path?
}

/** The seatd this machine runs: the person's own install, else splice's copy. */
internal class DefaultSeatdLocator(
    private val env: EnvReader = EnvReader(System::getenv),
) : SeatdLocator {
    override fun find(): Path? = SeatdOnMachine(env).find()?.seatd
}
