package splice.app.cli.setup

import splice.core.util.EnvReader
import splice.desktop.seatd.SeatdAdvice
import splice.desktop.seatd.SeatdChoice
import splice.desktop.seatd.SeatdConsent
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller

/** Install the required runtime before activation. Keep the older offer verb for earlier installers. */
internal class SeatdInstallCommand(
    private val env: EnvReader = EnvReader(System::getenv),
    private val prompts: SetupPrompts = SetupPrompts(),
    private val installer: SeatdCompanion = SeatdInstaller(env),
) {
    private val seatd = SetupSeatd(prompts, env, installer)

    /** A fresh Splice install includes its verified runtime. Never override a recorded refusal or a
     *  manually supplied runtime. A rollback can keep a newer, already installed version. */
    fun requireRuntime(): Int {
        if (usableRuntime()) return 0
        val consent = SeatdConsent(env)
        val choice = consent.choice()
        val unmanaged = choice == null && installer.hasInstallation()
        if (choice == SeatdChoice.DECLINED || unmanaged) {
            prompts.frame.step("Splice requires seatd. Run `splice setup --update` to approve installation.")
            return 1
        }
        prompts.frame.step(SeatdAdvice.about)
        val result = installer.install(SeatdAdvice.SETUP)
        SeatdAdvice.lines(result).forEach(prompts.frame::step)
        if (result is SeatdInstaller.Result.Failed) return 1
        consent.save(SeatdChoice.OPTED_IN)?.let(prompts.frame::step)
        return 0
    }

    private fun usableRuntime(): Boolean {
        if (!installer.ready()) return false
        return installer.onMachine()?.ours == false || installer.current()
    }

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
            prompts.frame.step("Splice requires seatd. Run: ${SeatdAdvice.SETUP}")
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
