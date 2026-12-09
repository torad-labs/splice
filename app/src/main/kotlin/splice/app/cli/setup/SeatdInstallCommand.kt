package splice.app.cli.setup

import splice.app.seatd.SeatdAdvice
import splice.app.seatd.SeatdChoice
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller

/** install.sh uses the same offer and record as setup. The shell can explicitly request advice only. */
internal class SeatdInstallCommand(
    env: EnvReader = EnvReader(System::getenv),
    private val prompts: SetupPrompts = SetupPrompts(),
    installer: SeatdCompanion = SeatdInstaller(env),
) {
    private val seatd = SetupSeatd(prompts, env, installer)

    fun run(showOnly: Boolean): Int {
        val launchable = seatd.pinned()
        val interactive = !showOnly && prompts.hasConsole()
        // install.sh lands the new jar over the one the person has, then calls this. Their one answer to
        // "Install seatd?" already covers a seatd that is here but is not this jar's pin, so it is brought to the pin
        // without asking again in two cases: the same version rebuilt (launchable, and no question could name it),
        // and a run that cannot ask. A different version on a terminal is still asked, and a decline stays recorded.
        if (launchable || !interactive) seatd.refresh()?.let { return if (it) 0 else 1 }
        if (seatd.installed()) return 0
        val choice = offerOrAdvise(interactive)
        val installed = seatd.apply(choice)
        if (choice != SeatdChoice.OPTED_IN) {
            prompts.frame.step("To add seatd later, run: ${SeatdAdvice.SETUP}")
        }
        return if (installed) 0 else 1
    }

    private fun offerOrAdvise(interactive: Boolean): SeatdChoice? = if (interactive) {
        seatd.offer()
    } else {
        prompts.frame.step(SeatdAdvice.about)
        null
    }
}
