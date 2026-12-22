// NEW: `splice setup --update`: the checkup of an install that is already set up, for a person whose splice just
// upgraded (`splice upgrade` points here from its "What's new / action needed" list). It asks nothing about the plans
// and heads already configured, and offers only what this release can do that the install does not do yet: seatd,
// side-by-side launchers not installed, all of Claude Desktop on splice, guided managed policy merge, MCP import and
// harness sync, Modes that are off, automatic updates, and agy readiness checks.
package splice.setup.wizard

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.launch.install.GeminiShimLaid
import splice.launch.install.InstallCommand
import splice.setup.capability.Capabilities
import splice.setup.capability.CapabilityGaps
import splice.setup.capability.DesktopFacts
import splice.setup.capability.Gap
import splice.setup.capability.GapKind
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

internal class SetupUpdate(
    private val prompts: SetupPrompts,
    private val env: EnvReader,
    private val effects: SetupEffects,
    private val detect: SetupProbe,
    desktopOn: DesktopOn = effects.desktop.on,
    private val modes: SetupModes = SetupModes(prompts, env),
    checks: UpdateChecks = DefaultUpdateChecks.create(prompts, env, effects),
) {
    private val frame = prompts.frame
    private val sync = SetupMcpSync(env)
    private val codexHooks = SetupCodexHooks(prompts)
    private val autoUpdate = SetupAutoUpdate(prompts, env)
    private val seatd = SetupSeatd(prompts, env, effects.seatd)
    private val desktopUpdate = SetupUpdateDesktop(frame, seatd, desktopOn, checks)

    private val claudeWrapped: Boolean
        get() = Cancellables.runCatchingBestEffort {
            val quiet = TerminalOutput { }
            InstallCommand(quiet, quiet).runsShim(CLAUDE_COMMAND, env)
        }.onFailure { HandledFailures.record("setup.update.check_claude_wrapped", it) }.getOrDefault(false)

    /** Optional offers may be declined after the required runtime is ready. */
    suspend fun run(): Boolean {
        frame.intro("splice setup --update")
        val path = TopologyLoader.configPath(env)
        if (!Files.exists(path)) {
            frame.step("splice is not set up here yet, so there is nothing to update")
            frame.outro("Run `splice setup` first.")
            return false
        }
        val runtime = seatd.update()
        if (runtime == SetupSeatd.UpdateOutcome.FAILED || !seatd.installed()) {
            frame.outroWarn("Splice requires seatd. Run `splice setup --update` in a terminal to install it.")
            return false
        }
        return finishUpdate(path, runtime)
    }

    private suspend fun finishUpdate(path: Path, runtime: SetupSeatd.UpdateOutcome): Boolean {
        val shimFailed = !shim()
        val facts = detect().capabilities
        val allGaps = facts?.let { CapabilityGaps(it, claudeWrapped).all() }.orEmpty()
        val gaps = if (shimFailed) allGaps else allGaps.filterNot { it.kind == GapKind.GEMINI_SHIM }
        val open = if (prompts.hasConsole()) {
            asked(path, facts, gaps, shimFailed, runtime) + if (shimFailed) 1 else 0
        } else {
            val shimListed = gaps.any { it.kind == GapKind.GEMINI_SHIM }
            unattended(gaps, shimFailed) + if (shimFailed && !shimListed) 1 else 0
        }
        effects.checkup(env)
        UpdateFooter.show(frame, open)
        return true
    }

    /** Each offer in turn, then what no offer here closes; returns how many open or skipped items were reported. */
    private suspend fun asked(
        path: Path,
        facts: Capabilities?,
        gaps: List<Gap>,
        shimFailed: Boolean,
        seatdResult: SetupSeatd.UpdateOutcome,
    ): Int {
        val kinds = gaps.map { it.kind }.toSet()
        val desktop = facts?.desktop
        val hooksReading = facts?.harness?.takeIf { it.codex != null }?.codexHooks
        val launcherOutcome = launchers(desktop)
        val desktopOutcome = desktopUpdate.desktop(desktop)
        val refreshed = if (desktopOutcome.offer == SetupOffer.DONE) detect().capabilities else null
        val currentFacts = refreshed ?: facts
        val currentGaps = refreshed?.let { CapabilityGaps(it, claudeWrapped).all() } ?: gaps
        val outcomes = listOf(
            Outcome(seatdResult.offer, seatdResult.open),
            launcherOutcome,
            desktopOutcome,
            desktopUpdate.managedPolicyOffer(currentGaps, currentFacts?.desktop?.managed),
            mcp(GapKind.MCP_SYNC in kinds),
            CODEX_OUTCOMES.getValue(codexHooks.offerUpdate(hooksReading)),
            modes(path),
            autoUpdate(path),
            desktopUpdate.agyReadiness(currentFacts?.harness?.agy),
        )
        val left = currentGaps.filter { it.kind in SAID_ONLY }
        left.forEach { frame.step(it.text) }
        DefaultUpdateChecks.printAskedSummary(frame, outcomes, left, shimFailed, NOTHING_NEW)
        return left.size + outcomes.sumOf { it.open }
    }

    /** With no terminal nothing can be asked: every gap is said, with where to set it up. */
    private fun unattended(gaps: List<Gap>, shimFailed: Boolean): Int {
        if (gaps.isEmpty()) {
            if (!shimFailed) frame.step(NOTHING_NEW)
            return 0
        }
        gaps.forEach { frame.step(it.text) }
        frame.step("Run `splice setup --update` in a terminal to set these up.")
        return gaps.size
    }

    /** The Antigravity shim, laid where it is missing or stale, and said when it was. False when the write failed. */
    private fun shim(): Boolean = when (val laid = effects.refreshGeminiShim()) {
        is GeminiShimLaid.Written -> true.also { frame.step("Laid the Antigravity shim at ${laid.path}") }
        is GeminiShimLaid.Failed -> false.also { frame.step("Could not lay the Antigravity shim (${laid.why})") }
        GeminiShimLaid.Current -> true
    }

    /** The side-by-side launchers not installed yet. */
    private fun launchers(desktop: DesktopFacts?): Outcome {
        val launchers = effects.launchers()
        if (!launchers.hasMissing(desktop)) return Outcome(SetupOffer.NOTHING)
        val choice = launchers.offer(prompts, desktop, onlyNew = true)
        val chosen = choice?.selectedCount ?: 0
        return if (choice == null || chosen == 0) {
            Outcome(SetupOffer.DECLINED)
        } else {
            val skipped = launchers.apply(choice, frame)
            Outcome(if (skipped < chosen) SetupOffer.DONE else SetupOffer.DECLINED, open = skipped)
        }
    }

    /** MCP import and harness sync, which offers itself where there is something to bring in or sync. */
    private suspend fun mcp(unsynced: Boolean): Outcome {
        val choice = sync.offer(prompts) ?: return Outcome(SetupOffer.DECLINED)
        if (!choice.active) return Outcome(if (unsynced) SetupOffer.DECLINED else SetupOffer.NOTHING)
        val result = sync.apply(choice, frame)
        return Outcome(if (result.done > 0) SetupOffer.DONE else SetupOffer.DECLINED, open = result.failed)
    }

    /** The Modes that are off; a running daemon is restarted onto any turned on. */
    private fun modes(path: Path): Outcome {
        val on = modes.offer(path) ?: return Outcome(SetupOffer.NOTHING)
        if (on.isEmpty()) return Outcome(SetupOffer.DECLINED)
        val failed = modes.save(path, on)
        val saved = failed < on.size
        val restarted = !saved || Cancellables.runCatchingBestEffort { effects.restart() }
            .onFailure { HandledFailures.record("setup.update.restart_after_modes", it) }
            .getOrDefault(false)
        if (saved && !restarted) {
            frame.step("Could not restart the daemon; restart splice for newly enabled modes to take effect.")
        }
        val open = failed + if (saved && !restarted) 1 else 0
        return Outcome(if (saved) SetupOffer.DONE else SetupOffer.DECLINED, open = open)
    }

    private fun autoUpdate(path: Path): Outcome = when {
        !autoUpdate.askable(path) -> Outcome(SetupOffer.NOTHING)
        !autoUpdate.offer(path) -> Outcome(SetupOffer.DECLINED)
        autoUpdate.save(path, true) -> Outcome(SetupOffer.DONE)
        else -> Outcome(SetupOffer.DECLINED, open = 1)
    }

    /** One offer's status and how many requested items under it were skipped or failed. */
    internal data class Outcome(val offer: SetupOffer, val open: Int = 0)
}

private const val NOTHING_NEW = "Nothing new to set up in what splice checked."

// Only systemd for the MCP hub stays say-only; managed settings now have a guided merge/install offer above.
private val SAID_ONLY = setOf(GapKind.HUB_SYSTEMD)

private val CODEX_OUTCOMES = mapOf(
    SetupCodexHooks.UpdateOutcome.NOTHING to SetupUpdate.Outcome(SetupOffer.NOTHING),
    SetupCodexHooks.UpdateOutcome.DECLINED to SetupUpdate.Outcome(SetupOffer.DECLINED),
    SetupCodexHooks.UpdateOutcome.DONE to SetupUpdate.Outcome(SetupOffer.DONE),
    SetupCodexHooks.UpdateOutcome.FAILED to SetupUpdate.Outcome(SetupOffer.DECLINED, open = 1),
)
