// NEW: Claude Desktop, managed-policy, and agy-readiness update steps for `splice setup --update`.
package splice.setup.wizard

import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.desktop.seatd.SeatdChoice
import splice.desktop.setup.DesktopMode
import splice.setup.capability.DesktopFacts
import splice.setup.capability.Gap
import splice.setup.capability.GapKind
import splice.setup.capability.WrapperSettings
import splice.setup.desktop.DESKTOP_REASSURANCE
import splice.terminal.WizardFrame
import java.nio.file.Path

/** Guided managed-policy and agy-readiness checks bundled for [SetupUpdate]. */
internal data class UpdateChecks(
    val managedPolicy: SetupManagedPolicy,
    val agyCheck: SetupAgyCheck,
)

internal object DefaultUpdateChecks {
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
    /** Isolated Claude (Splice) gateway mode on splice, offered where Desktop is installed and off splice or on the
     *  older Code-tab door. Never silently hides the offer when seatd is missing: explains that Desktop needs seatd
     *  and lets the user opt in to install seatd and enable Claude (Splice) right here. */
    suspend fun desktop(desktop: DesktopFacts?): SetupUpdate.Outcome {
        if (desktop == null || !desktop.offersGateway()) return SetupUpdate.Outcome(SetupOffer.NOTHING)
        val question = if (desktop.mode == DesktopMode.STANDARD) MOVE_QUESTION else TURN_ON_QUESTION
        frame.step(DESKTOP_REASSURANCE)
        // Enter turns it on in every mode offered (Dec 9, 2026; only the move off the older door was Yes).
        return when {
            !seatd.installed() -> desktopNeedingSeatd()
            !frame.confirm(question, true) -> SetupUpdate.Outcome(SetupOffer.DECLINED)
            Cancellables.runCatchingBestEffort { desktopOn() }
                .onFailure { HandledFailures.record("setup.update_desktop.enable", it) }
                .getOrDefault(false) ->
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
        frame.step("Claude (Splice) gateway mode needs seatd for Code-tab Gemini and live model switching.")
        val optIn = frame.confirm("Install seatd and enable Claude (Splice) gateway mode?", true)
        if (!optIn) return SetupUpdate.Outcome(SetupOffer.DECLINED)
        val result = seatd.prepare(SeatdChoice.OPTED_IN)
        val enabled = Cancellables.runCatchingBestEffort { desktopOn.enable(result) }
            .onFailure { HandledFailures.record("setup.update_desktop.enable_with_seatd", it) }
            .getOrDefault(false)
        return if (enabled) SetupUpdate.Outcome(SetupOffer.DONE) else SetupUpdate.Outcome(SetupOffer.DECLINED, open = 1)
    }
}

private const val MOVE_QUESTION =
    "Move Claude Desktop from the older Code-tab door to Claude (Splice) gateway mode (`splice desktop on`)?"

private const val TURN_ON_QUESTION = "Turn on Claude (Splice) gateway mode now (`splice desktop on`)?"
