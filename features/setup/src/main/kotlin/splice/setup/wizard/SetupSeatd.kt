package splice.setup.wizard

import splice.core.terminal.ANSWER_NEEDED_EXIT
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.seatd.SeatdAdvice
import splice.desktop.seatd.SeatdChoice
import splice.desktop.seatd.SeatdConsent
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.terminal.Choice
import splice.terminal.ChoicePrompt

internal enum class SeatdStep { SETUP, UPDATE, INSTALLER, AFTERCARE }

internal enum class SeatdSetupAnswer(val summary: String) {
    INSTALL("Install seatd"),
    WITHOUT("Go on without seatd"),
    STOP("Stop"),
}

/** One decision for the installer, setup and Desktop. Asking never writes; a wizard can still cancel the plan. */
internal class SetupSeatd(
    env: EnvReader,
    private val installer: SeatdCompanion,
    private val out: TerminalOutput,
    private val menu: ChoicePrompt,
    terminal: Boolean,
) {
    private val attended = terminal && env("SPLICE_NONINTERACTIVE") != "1"
    private val option = env("SPLICE_SEATD")
    private val consent = SeatdConsent(env)
    var failureExit: Int = 1
        private set

    /** Null means no action. The installer includes seatd by default. An upgrade only offers it to a person who
     *  has not decided yet; aftercare handles refreshing an existing installation. */
    fun answer(mode: SeatdStep = SeatdStep.SETUP): SeatdSetupAnswer? {
        if (option != null && option !in listOf("yes", "no")) {
            out.line("SPLICE_SEATD must be yes or no.")
            return SeatdSetupAnswer.STOP
        }
        if (installer.onMachine()?.ours == false || installer.current()) return null
        val saved = consent.choice()
        if (mode == SeatdStep.AFTERCARE && skipOffer(saved)) return null
        return choose(saved, mode)
    }

    private fun skipOffer(saved: SeatdChoice?) = option == null && (!attended || saved != null)

    private fun choose(saved: SeatdChoice?, mode: SeatdStep): SeatdSetupAnswer? {
        return when (option) {
            "yes" -> SeatdSetupAnswer.INSTALL
            "no" -> SeatdSetupAnswer.WITHOUT
            else -> remembered(saved, mode) ?: offered(mode)
        }
    }

    private fun offered(mode: SeatdStep) =
        if (mode == SeatdStep.INSTALLER || !attended) SeatdSetupAnswer.INSTALL else ask()

    private fun remembered(saved: SeatdChoice?, mode: SeatdStep): SeatdSetupAnswer? = when (saved) {
        SeatdChoice.OPTED_IN -> SeatdSetupAnswer.INSTALL
        SeatdChoice.DECLINED -> if (mode == SeatdStep.UPDATE && attended) null else SeatdSetupAnswer.WITHOUT
        null -> null
    }

    private fun ask(retry: Boolean = false): SeatdSetupAnswer {
        if (!retry) out.line(SeatdAdvice.about)
        out.line(SeatdAdvice.WITHOUT)
        val title = if (retry) "How would you like to go on?" else "Install seatd?"
        val choices = listOf(
            Choice(if (retry) "Try again" else SeatdSetupAnswer.INSTALL.summary),
            Choice(SeatdSetupAnswer.WITHOUT.summary),
            Choice(SeatdSetupAnswer.STOP.summary),
        )
        return menu.choose(title, choices)?.let { SeatdSetupAnswer.entries[it] } ?: SeatdSetupAnswer.STOP
    }

    fun apply(answer: SeatdSetupAnswer?): Boolean {
        var choice = answer
        while (choice == SeatdSetupAnswer.INSTALL) {
            val result = installer.install()
            SeatdAdvice.lines(result).forEach(out::line)
            if (result !is SeatdInstaller.Result.Failed) {
                consent.save(SeatdChoice.OPTED_IN)?.let(out::line)
                return true
            }
            if (installer.onMachine() != null) {
                out.line("The existing seatd is still installed. Run splice setup --update to try again.")
                return true
            }
            val optional = !attended && option == null
            if (optional && result.kind == SeatdInstaller.Failure.DOWNLOAD_FAILED) {
                out.line("Continuing with Splice. The seatd download is still pending. ${SeatdAdvice.WITHOUT}")
                out.line(SeatdAdvice.TO_ADD)
                return true
            }
            if (!attended) {
                out.line("To go on without seatd, set SPLICE_SEATD=no and run this again. ${SeatdAdvice.WITHOUT}")
                failureExit = ANSWER_NEEDED_EXIT
                return false
            }
            choice = ask(retry = true)
        }
        if (choice == SeatdSetupAnswer.WITHOUT) without()
        return choice != SeatdSetupAnswer.STOP
    }

    private fun without() {
        if (consent.choice() == SeatdChoice.DECLINED) {
            out.line("Skipping the seatd download: you said no earlier (${consent.file}).")
        } else {
            consent.save(SeatdChoice.DECLINED)?.let(out::line)
        }
        if (installer.onMachine() == null) out.line(SeatdAdvice.WITHOUT)
        out.line(SeatdAdvice.TO_ADD)
    }
}
