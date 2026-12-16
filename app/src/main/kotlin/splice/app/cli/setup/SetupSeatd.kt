package splice.app.cli.setup

import splice.app.capability.SeatdRefresh
import splice.app.seatd.SeatdAdvice
import splice.app.seatd.SeatdChoice
import splice.app.seatd.SeatdConsent
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller

/** The companion question is separate from confirming the setup plan. Only applying a plan records the answer. */
internal class SetupSeatd(
    private val prompts: SetupPrompts,
    private val env: EnvReader,
    private val installer: SeatdCompanion,
) {
    private val recovery = prompts.recovery()

    /** Nothing is left to install: this release's copy is here, or the person runs a seatd of their own, which is
     *  theirs to keep. An older copy of splice's is neither, so it is still asked about. */
    fun installed(): Boolean = installer.ready()

    /** This release's own copy is here and launches. */
    fun pinned(): Boolean = installer.installed() != null

    fun offer(defaultYes: Boolean = false): SeatdChoice? {
        if (!prompts.hasConsole() || installed()) return null
        prompts.frame.step(SeatdAdvice.about)
        prompts.frame.step(SeatdAdvice.WITHOUT)
        val yes = prompts.frame.confirm(SeatdAdvice.SEATD_INSTALL_QUESTION, defaultYes)
        return if (yes) SeatdChoice.OPTED_IN else SeatdChoice.DECLINED
    }

    fun summary(choice: SeatdChoice?): List<String> = when (choice) {
        SeatdChoice.OPTED_IN -> listOf("Install the optional seatd runtime")
        SeatdChoice.DECLINED -> listOf("Leave the optional seatd runtime uninstalled")
        null -> emptyList()
    }

    /** What `splice setup --update`'s companion step came to. */
    enum class UpdateOutcome(val offer: SetupOffer, val open: Int = 0) {
        NOTHING(SetupOffer.NOTHING),
        DECLINED(SetupOffer.DECLINED),
        DONE(SetupOffer.DONE),
        FAILED(SetupOffer.DECLINED, open = 1),
    }

    /** The consented install brought to this release's pin (SeatdRefresh): null when there was nothing to do, true when
     *  the pin is in place, false when it failed, which the lines said, with the old install untouched. */
    fun refresh(): Boolean? {
        val result = SeatdRefresh(env, installer).run() ?: return null
        SeatdAdvice.lines(result).forEach(prompts.frame::step)
        return result !is SeatdInstaller.Result.Failed
    }

    fun update(): UpdateOutcome {
        val refreshed = when {
            installer.onMachine()?.ours == false -> UpdateOutcome.NOTHING
            pinned() || installer.hasInstallation() ->
                refresh()?.let { if (it) UpdateOutcome.DONE else UpdateOutcome.FAILED }
            else -> null
        }
        return refreshed ?: offerAndApply()
    }

    private fun offerAndApply(): UpdateOutcome {
        val choice = offer() ?: return UpdateOutcome.NOTHING
        val applied = apply(choice)
        return when {
            choice != SeatdChoice.OPTED_IN -> UpdateOutcome.DECLINED
            applied -> UpdateOutcome.DONE
            else -> UpdateOutcome.FAILED
        }
    }

    enum class Result { READY, BASIC, CANCELLED }

    fun apply(choice: SeatdChoice?): Boolean = when (prepare(choice)) {
        Result.READY -> true
        Result.BASIC -> choice == SeatdChoice.DECLINED
        Result.CANCELLED -> false
    }

    fun prepare(choice: SeatdChoice?): Result {
        if (choice == null) return Result.READY
        SeatdConsent(env).save(choice)?.let(prompts.frame::step)
        if (choice == SeatdChoice.DECLINED) return Result.BASIC
        return installWithRecovery()
    }

    private fun installWithRecovery(): Result {
        val frame = prompts.frame
        while (true) {
            val result = installer.install(SeatdAdvice.SETUP)
            SeatdAdvice.lines(result).forEach(frame::step)
            if (result !is SeatdInstaller.Result.Failed) return Result.READY
            val picked = recovery.choose(
                "seatd install failed. How would you like to continue?",
                SEATD_SETUP_RECOVERY,
                defaultIndex = 0,
            )
            when (picked) {
                0 -> continue
                1 -> return Result.BASIC
                else -> return Result.CANCELLED
            }
        }
    }
}

private val SEATD_SETUP_RECOVERY = listOf(
    RecoveryOption("Retry download"),
    RecoveryOption("Continue without seatd (no Gemini/live-switch)"),
    RecoveryOption("Cancel"),
)
