// NEW: `splice setup` — guided flow on the prompt toolkit (cli-wizard CW-7, CW-10).
// Confirm is load-bearing: declining writes nothing. Non-TTY takes every default and
// writes the same topology the pre-campaign command wrote. Extra heads are ticked from
// AddProfiles and installed by calling AddCommand; the wizard never writes those tables.
package splice.app.cli.setup

import splice.app.InstallWiring
import splice.app.auth.LoginAttempt
import splice.app.capability.DesktopFacts
import splice.app.cli.AdminSupport
import splice.app.cli.auth.TerminalSignIn
import splice.app.cli.desktop.DESKTOP_REASSURANCE
import splice.app.desktop.setup.DesktopMode
import splice.configuration.add.AddProfiles
import splice.configuration.add.DaemonUpProbe
import splice.configuration.add.LAUNCH_CLAUDE
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.launch.install.InstallCommand
import splice.launch.install.InstallLayout
import splice.launch.install.InstallResult
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

/** The `setup` verb, and `setup --update` (SetupUpdate). Production constructs with defaults. */
internal class SetupCommand(
    private val loginHead: HeadSignIn? = null,
    /** V4-176: the terminal seams as one collaborator — see SetupPrompts for why they were
     *  always one. A test replaces the bundle; production takes its defaults. */
    private val prompts: SetupPrompts = SetupPrompts(),
    private val detect: SetupProbe = SetupProbe {
        SetupDetection(
            EnvReader(System::getenv),
            CredentialPresenceProbe { path -> AdminSupport.authPresent(path) },
            DaemonUpProbe { port -> AdminSupport.daemonUp(port) },
        ).detect()
    },
    private val env: EnvReader = EnvReader(System::getenv),
    private val profiles: AddProfiles = AddProfiles(),
    private val effects: SetupEffects = SetupEffects(env),
    /** The optional local-model step (rig), on this class's env and restart. */
    private val localModel: SetupLocalModel = SetupLocalModel(prompts, env, effects.restart),
) {
    private val frame = prompts.frame
    private val stepOut = TerminalOutput { frame.step(it) }
    private val menu = SetupMenu(frame, profiles)
    private val mcpShare = SetupMcpShare(prompts, InstallWiring.units(env), env)
    private val codexHooks = SetupCodexHooks(prompts)
    private val headChoices = SetupHeadChoices(prompts, profiles)
    private val modes = SetupModes(prompts, env)
    private val autoUpdate = SetupAutoUpdate(prompts, env)
    private val seatd = SetupSeatd(prompts, env, effects.seatd)
    private val managedPolicy = SetupManagedPolicy(env, stepOut, prompts.recovery(), effects.desktop.managed)
    private val agyCheck = SetupAgyCheck(
        env,
        stepOut,
        prompts.recovery(),
        effects.seatd,
        effects.desktop.managed,
        effects.restart,
    )

    /** The wizard, or with [update] the checkup of an existing install that offers only what is new (SetupUpdate). */
    internal suspend fun setup(update: Boolean = false): Boolean =
        if (update) SetupUpdate(prompts, env, effects, detect).run() else runWizard()

    private suspend fun runWizard(): Boolean = when (val answer = ask()) {
        is WizardAnswer.Cancelled -> frame.cancel(answer.reason)
        is WizardAnswer.Plan -> install(answer)
    }

    /** The questions, up to the operator's go: the plan to install, or the reason the wizard ends without it. */
    private suspend fun ask(): WizardAnswer {
        frame.intro("splice setup")
        val facts = detect()
        menu.printDetected(facts)
        val path = TopologyLoader.configPath(env)
        val launchers = effects.launchers()
        val picker = effects.heads(profiles, prompts, env)
        // The list of plans is the first question, so leaving it with Escape or Ctrl-C ends setup.
        val heads = picker.offer(facts, path) ?: return WizardAnswer.Cancelled("cancelled")
        val choices = headChoices.ask(heads)
        val launcherChoice = launchers.offer(prompts, facts.capabilities?.desktop)
            ?: return WizardAnswer.Cancelled("cancelled")
        return confirmPlan(path, facts, launcherChoice, HeadSelection(picker, heads, choices))
    }

    private data class HeadSelection(
        val picker: SetupHeads,
        val heads: List<String>,
        val choices: Map<String, HeadChoice>,
    )

    private fun confirmPlan(
        path: Path,
        facts: SetupFacts,
        launcherChoice: LauncherChoice,
        selection: HeadSelection,
    ): WizardAnswer {
        val bin = InstallLayout().localBin(env)
        val launchers = effects.launchers()
        val local = localModel.offer(path)
        val hasProvider = selection.heads.isNotEmpty() || local || hasExistingProviders(path)
        val enableDesktop = offerDesktopGateway(facts.capabilities?.desktop, hasProvider)
        val share = mcpShare.ask(path) ?: return WizardAnswer.Cancelled("cancelled")
        val hooksChoice = codexHooks.offer(facts)
        val agyBinary = facts.capabilities?.harness?.agy
        val wantsSeatd = enableDesktop || launcherChoice.desktopApp || agyBinary != null
        val extras = SetupExtras(
            local,
            share,
            modes.offer(path).orEmpty(),
            autoUpdate.offer(path),
            hooksChoice,
            seatd.offer(defaultYes = wantsSeatd),
            enableDesktop,
        )
        val desktopLine = listOf("Enable Claude Desktop gateway (splice desktop on)").filter { enableDesktop }
        val summary = menu.summaryLines(path, bin, selection.heads, launchers.summaryLines(launcherChoice)) +
            selection.choices.values.map { it.summary } + desktopLine + localModel.summary(local) +
            mcpShare.summary(share) + codexHooks.summary(hooksChoice) + modes.summary(extras.modes) +
            autoUpdate.summary(extras.autoUpdate)
        frame.note("Summary", summary + seatd.summary(extras.seatd))
        if (!frame.confirm("Install now?", true)) return WizardAnswer.Cancelled("not installing")
        effects.choose(selection.choices)
        return WizardAnswer.Plan(path, launchers, launcherChoice, selection.picker, selection.heads, extras, agyBinary)
    }

    private fun hasExistingProviders(path: Path): Boolean {
        if (!Files.exists(path)) return false
        return Cancellables.runCatchingBestEffort {
            val topology = TopologyLoader.parse(Files.readString(path))
            topology.providers.isNotEmpty() || topology.heads.isNotEmpty()
        }
            .onFailure { HandledFailures.record("cli.setup.read_topology", it) }
            .getOrDefault(false)
    }

    private fun offerDesktopGateway(desktop: DesktopFacts?, hasProvider: Boolean): Boolean {
        val offered = hasProvider && prompts.hasConsole() && desktop?.offersGateway() == true
        if (desktop == null || !offered) return false
        frame.step(DESKTOP_REASSURANCE)
        val question = if (desktop.mode == DesktopMode.STANDARD) {
            "Move Claude Desktop from the older Code-tab door to Claude (Splice) gateway mode now " +
                "(`splice desktop on`)?"
        } else {
            "Turn on Claude (Splice) gateway mode now (`splice desktop on`)?"
        }
        // Enter turns it on (Dec 9, 2026; it was No): Claude (Splice) leaves the regular app as it is.
        return frame.confirm(question, true)
    }

    private suspend fun install(plan: WizardAnswer.Plan): Boolean {
        if (!linked()) return false
        val landed = plan.picker.addAll(plan.heads)
        plan.launchers.apply(plan.launcherChoice, frame)
        localModel.install(plan.extras.local)
        seatd.apply(plan.extras.seatd)
        val topology = TopologyLoader.loadOrMaterialize(plan.path)
        mcpShare.save(plan.path, plan.extras.share)
        mcpShare.hub(plan.path, plan.extras.share)
        codexHooks.apply(plan.extras.codexHooks)
        modes.save(plan.path, plan.extras.modes)
        autoUpdate.save(plan.path, plan.extras.autoUpdate)
        if (plan.extras.modes.isNotEmpty()) effects.restart()
        applyDesktopAndAgy(plan)
        val signIn = SetupSignIn(
            loginHead ?: HeadSignIn { key ->
                val provider = topology.providers.getValue(key)
                TerminalSignIn().login(LoginAttempt(key, provider))
            },
            env,
        )
        // Without a terminal there is no consent to launch OAuth. The next steps still name each missing login.
        val ok = !prompts.hasConsole() || signIn.signInPending(topology)
        headChoices.checkLive(landed, topology, env)
        effects.checkup(env)
        val quiet = TerminalOutput { }
        val cliReady = InstallCommand(quiet, quiet).runsShim(CLAUDE_SPLICE_COMMAND, env)
        signIn.printNextSteps(topology, if (cliReady) CLAUDE_SPLICE_COMMAND else LAUNCH_CLAUDE)
        val outro = if (topology.providers.isEmpty() && topology.heads.isEmpty()) {
            "No provider configured yet. Run `splice setup` or `splice add <provider>` to connect one."
        } else {
            "You're set."
        }
        frame.outro(outro)
        return ok
    }

    private suspend fun applyDesktopAndAgy(plan: WizardAnswer.Plan) {
        if (plan.extras.enableDesktop) {
            val enabled = Cancellables.runCatchingBestEffort { effects.desktop.on() }.getOrElse { failure ->
                HandledFailures.record("cli.setup.enable_desktop", failure)
                false
            }
            if (enabled) {
                managedPolicy.install(allowSudo = prompts.hasConsole() && System.console() != null)
            } else {
                frame.step("Could not enable Claude Desktop gateway now; run `splice desktop on` after setup.")
            }
        } else if (plan.launcherChoice.desktopApp && prompts.hasConsole()) {
            managedPolicy.install(allowSudo = System.console() != null)
        }
        if (plan.agyBinary != null) {
            agyCheck.check(plan.agyBinary)
        }
    }

    /** The install step under its spinner: true when every wrapper is linked. */
    private fun linked(): Boolean {
        val said = mutableListOf<String>()
        prompts.spinner.start("Installing")
        val result = Cancellables.runCatchingBestEffort { runInstall(TerminalOutput { said += it }) }
        val installed = result.getOrNull() is InstallResult.Linked
        if (installed) prompts.spinner.stop("Installed wrappers") else prompts.spinner.fail("Install failed")
        said.forEach { frame.step(it.removePrefix("splice: ")) }
        result.getOrNull()?.let { if (it is InstallResult.Refused) System.err.println("splice: ${it.sentence}") }
        result.exceptionOrNull()?.let { throw it }
        return installed
    }

    /** The starter file, then every command the topology names. */
    private fun runInstall(output: TerminalOutput): InstallResult {
        InstallWiring.init(env, output)
        return InstallCommand(output, TerminalOutput(System.err::println)).install("--all", env)
    }
}
