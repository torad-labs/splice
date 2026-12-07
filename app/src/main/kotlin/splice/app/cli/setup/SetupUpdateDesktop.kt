// NEW: Claude Desktop, managed-policy, and agy-readiness update steps for `splice setup --update`.
package splice.app.cli.setup

import splice.app.capability.DesktopFacts
import splice.app.capability.Gap
import splice.app.capability.GapKind
import splice.app.capability.WrapperSettings
import splice.app.cli.desktop.APP_COSTS
import splice.app.cli.desktop.DESKTOP_REASSURANCE
import splice.app.cli.desktop.DesktopCommand
import splice.app.desktop.setup.DesktopMode
import splice.app.seatd.SeatdChoice
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.terminal.WizardFrame
import java.nio.file.Path

/** Guided managed-policy and agy-readiness checks bundled for [SetupUpdate]. */
internal data class UpdateChecks(
    val managedPolicy: SetupManagedPolicy,
    val agyCheck: SetupAgyCheck,
)

internal object DefaultUpdateChecks {
    fun defaultDesktopOn(env: EnvReader): DesktopOn = DesktopOn {
        DesktopCommand(env).run(listOf("on", "--yes")) == 0
    }

    fun create(prompts: SetupPrompts, env: EnvReader, effects: SetupEffects): UpdateChecks = UpdateChecks(
        managedPolicy = SetupManagedPolicy(
            env,
            TerminalOutput { prompts.frame.step(it) },
            prompts.recovery(),
            effects.desktop.managed,
        ),
        agyCheck = SetupAgyCheck(
            env,
            TerminalOutput { prompts.frame.step(it) },
            prompts.recovery(),
            effects.seatd,
            effects.desktop.managed,
            effects.restart,
        ),
    )

    fun printAskedSummary(
        frame: WizardFrame,
        outcomes: List<SetupUpdate.Outcome>,
        left: List<Gap>,
        shimFailed: Boolean,
        nothingNewText: String,
    ) {
        val clean = outcomes.all { it.offer == SetupOffer.NOTHING } && left.isEmpty()
        when {
            clean && !shimFailed -> frame.step(nothingNewText)
            outcomes.none { it.offer == SetupOffer.DONE } ->
                frame.step("Nothing changed; `splice setup --update` asks again any time.")
        }
    }
}

internal class SetupUpdateDesktop(
    private val frame: WizardFrame,
    private val seatd: SetupSeatd,
    private val desktopOn: DesktopOn,
    private val checks: UpdateChecks,
) {
    /** All of Claude Desktop on splice, offered where Desktop is installed and off splice or on the older door.
     *  Never silently hides the offer when seatd is missing: explains that Desktop needs seatd and lets the user
     *  opt in to install seatd and enable Desktop right here. */
    suspend fun desktop(desktop: DesktopFacts?): SetupUpdate.Outcome {
        val mode = desktop?.takeIf { it.program != null }?.mode
        if (mode == null || mode !in INSTALLABLE_DESKTOP_MODES) return SetupUpdate.Outcome(SetupOffer.NOTHING)
        val question = DESKTOP_QUESTIONS.getValue(mode)
        frame.step(DESKTOP_REASSURANCE)
        return when {
            !seatd.installed() -> desktopNeedingSeatd()
            !frame.confirm(question, mode == DesktopMode.STANDARD) || !confirmDesktopCosts() ->
                SetupUpdate.Outcome(SetupOffer.DECLINED)
            Cancellables.runCatchingBestEffort { desktopOn() }.getOrDefault(false) ->
                SetupUpdate.Outcome(SetupOffer.DONE)
            else -> SetupUpdate.Outcome(SetupOffer.DECLINED, open = 1)
        }
    }

    fun managedPolicyOffer(gaps: List<Gap>, known: WrapperSettings?): SetupUpdate.Outcome {
        val gap = gaps.firstOrNull { it.kind == GapKind.MANAGED_SETTINGS }
            ?: return SetupUpdate.Outcome(SetupOffer.NOTHING)
        val outcome = checks.managedPolicy.offer(gapSummary = gap.text, knownSettings = known)
        return when (outcome) {
            ManagedPolicyOutcome.ALREADY_SET, ManagedPolicyOutcome.INSTALLED -> SetupUpdate.Outcome(SetupOffer.DONE)
            ManagedPolicyOutcome.MANUAL_SHOWN,
            ManagedPolicyOutcome.SKIPPED,
            ManagedPolicyOutcome.FAILED,
            ManagedPolicyOutcome.NON_INTERACTIVE,
            -> SetupUpdate.Outcome(SetupOffer.DECLINED, open = 1)
        }
    }

    suspend fun agyReadiness(agy: Path?): SetupUpdate.Outcome {
        if (agy == null) return SetupUpdate.Outcome(SetupOffer.NOTHING)
        val report = checks.agyCheck.check(agy)
        return when {
            report.loginRan -> SetupUpdate.Outcome(SetupOffer.DONE)
            report.authStatus == AgyAuthStatus.SIGNED_OUT -> SetupUpdate.Outcome(SetupOffer.DECLINED, open = 1)
            else -> SetupUpdate.Outcome(SetupOffer.NOTHING)
        }
    }

    private suspend fun desktopNeedingSeatd(): SetupUpdate.Outcome {
        frame.step("Claude Desktop on splice needs seatd for Code-tab Gemini and live model switching.")
        val optIn = frame.confirm("Install seatd and enable Claude Desktop on splice?", false)
        return when {
            !optIn -> SetupUpdate.Outcome(SetupOffer.DECLINED)
            !seatd.apply(SeatdChoice.OPTED_IN) -> SetupUpdate.Outcome(SetupOffer.DECLINED, open = 1)
            !confirmDesktopCosts() -> SetupUpdate.Outcome(SetupOffer.DECLINED)
            Cancellables.runCatchingBestEffort { desktopOn() }.getOrDefault(false) ->
                SetupUpdate.Outcome(SetupOffer.DONE)
            else -> SetupUpdate.Outcome(SetupOffer.DECLINED, open = 1)
        }
    }

    private fun confirmDesktopCosts(): Boolean {
        frame.step(APP_COSTS)
        val accepted = frame.confirm("Put Claude Desktop on splice?", false)
        if (!accepted) frame.step("Nothing was changed.")
        return accepted
    }
}

private val INSTALLABLE_DESKTOP_MODES = setOf(DesktopMode.OFF, DesktopMode.STANDARD, DesktopMode.SIDE_BY_SIDE)

private val DESKTOP_QUESTIONS = mapOf(
    DesktopMode.STANDARD to
        "Move Claude Desktop from the older Code-tab door to all of Desktop on splice (`splice desktop on`)?",
    DesktopMode.SIDE_BY_SIDE to
        "Move Claude Desktop from side-by-side to all of Desktop on splice (`splice desktop on`)?",
    DesktopMode.OFF to "Put all of Claude Desktop (Chat, Cowork, Code) on splice now (`splice desktop on`)?",
)
