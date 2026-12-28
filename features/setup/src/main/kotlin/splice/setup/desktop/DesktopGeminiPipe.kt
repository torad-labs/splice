package splice.setup.desktop

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.seatd.SeatdAdvice
import splice.desktop.seatd.SeatdChoice
import splice.desktop.seatd.SeatdConsent
import splice.launch.install.GEMINI_CODE_HELP
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import java.nio.file.Path

/** Resolve again at launch: an external installation may have moved since the wrapper was laid.
 * A Code launch has no interactive prompt. Repair the pinned bundle only with existing consent. */
internal class DesktopGeminiPipe(
    private val env: EnvReader,
    private val err: TerminalOutput,
    private val seatd: SeatdCompanion = SeatdInstaller(env),
) {
    fun resolve(): Path? {
        seatd.onMachine()?.let { return it.pipe }
        val consented = when (env("SPLICE_SEATD")) {
            "yes" -> true
            null -> SeatdConsent(env).choice() == SeatdChoice.OPTED_IN
            else -> false
        }
        if (consented) {
            SeatdAdvice.lines(seatd.install()).forEach(err::line)
            seatd.onMachine()?.let { return it.pipe }
        }
        err.line(GEMINI_CODE_HELP)
        return null
    }
}
