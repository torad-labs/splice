// NEW: the steps of `splice setup` that change the machine (SetupEffects), and `splice add` as setup runs it
// (CommandAdd). Split from SetupCommand.kt (Nov 23, 2026, concentration), which keeps the flow.
package splice.app.cli.setup

import splice.app.AddWiring
import splice.app.LifecycleWiring
import splice.app.cli.desktop.DesktopCommand
import splice.client.ManagedSettings
import splice.configuration.add.AddDoctor
import splice.configuration.add.AddProfiles
import splice.configuration.add.DaemonRestart
import splice.core.util.EnvReader
import splice.launch.install.GeminiShim
import splice.launch.install.GeminiShimLaid
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller

/** `splice desktop on`, as `setup --update` runs it: true when Desktop was put on splice. */
internal fun interface DesktopOn {
    suspend operator fun invoke(): Boolean

    suspend fun basic(): Boolean = invoke()

    suspend fun enable(result: SetupSeatd.Result): Boolean = when (result) {
        SetupSeatd.Result.READY -> invoke()
        SetupSeatd.Result.BASIC -> basic()
        SetupSeatd.Result.CANCELLED -> false
    }
}

internal class EnableDesktop(private val env: EnvReader) : DesktopOn {
    override suspend fun invoke(): Boolean = DesktopCommand(env).run(listOf("on", "--yes")) == 0

    override suspend fun basic(): Boolean = DesktopCommand(env).enableBasic() == 0
}

/** Desktop-gateway and managed-settings seams bundled for [SetupEffects]. */
internal data class DesktopEffects(
    val on: DesktopOn,
    val managed: ManagedSettings = ManagedSettings(),
)

/** The steps of `setup` that change the machine, beside install: the profile add,
 *  the daemon restart and the launchers. Not prompts, which is the line SetupPrompts draws. Each reads through [env],
 *  not a fresh `EnvReader(System::getenv)`, so a test's hermetic environment is the one every step sees (V4-177). */
internal class SetupEffects(
    private val env: EnvReader,
    /** The `splice add` arguments each plan's answers add (SetupHeadChoices): its models and their windows. */
    private val choices: MutableMap<String, List<String>> = mutableMapOf(),
    private val add: ProfileAdd = CommandAdd(choices),
    val restart: DaemonRestart = DaemonRestart { LifecycleWiring.restart() },
    private val launchers: SetupLaunchers = SetupLaunchers(env),
    val seatd: SeatdCompanion = SeatdInstaller(env),
    val desktop: DesktopEffects = DesktopEffects(
        on = EnableDesktop(env),
    ),
) {
    fun heads(profiles: AddProfiles, prompts: SetupPrompts, env: EnvReader): SetupHeads =
        SetupHeads(profiles, prompts.pickHeads, add, restart, prompts.hasConsole, env, prompts.frame)

    fun launchers(): SetupLaunchers = launchers

    /** Upkeep, never an offer: the shim is laid again where it is missing or stale. Returns what the lay did. */
    fun refreshGeminiShim(): GeminiShimLaid = GeminiShim(env).lay()

    /** `splice doctor`, once, at the end of setup: with no plan connected as much as with three. */
    fun checkup(env: EnvReader) = add.checkup(env)

    /** What each plan's add carries beyond `--yes`, from the person's answers. */
    fun choose(answers: Map<String, HeadChoice>) {
        choices.clear()
        answers.forEach { (name, choice) -> choices[name] = choice.addArgs }
    }
}

/** `splice add <profile> --yes` as setup runs it. Each add would restart the daemon and end on `splice doctor`: setup
 *  restarts once after its last plan and runs the checkup once too. Until Nov 11, 2026 a setup that added three plans
 *  printed the whole report three times. */
private class CommandAdd(private val choices: Map<String, List<String>>) : ProfileAdd {
    override suspend fun invoke(name: String): Boolean =
        AddWiring.add(restart = DaemonRestart { true }, doctor = AddDoctor { true })
            .add(listOf(name, "--yes") + choices[name].orEmpty(), EnvReader(System::getenv))

    override fun checkup(env: EnvReader) {
        AddWiring.checkup()(env)
    }
}
