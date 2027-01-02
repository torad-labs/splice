// NEW: compose the daemon's CLI lifecycle — `splice restart`, and the cold start `splice dashboard`
// shares with it — with the terminal, the environment and the running jar (LAYOUT-01). The verbs
// moved to features/lifecycle; where this build's jar lives is app's to answer (ExecutableJar).
// V4-220 item 4: and the console's upgrade, run in its own user scope.
package splice.app

import splice.app.cli.ConfigFixOffer
import splice.app.daemon.BootRead
import splice.core.GATEWAY_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.daemonclient.ExecutableJar
import splice.diagnostics.probe.LocalRowBootFindings
import splice.launch.install.InstallLayout
import splice.lifecycle.prices.PriceRefresh
import splice.lifecycle.prices.PriceRefreshSettings
import splice.lifecycle.restart.RestartChecks
import splice.lifecycle.restart.RestartCommand
import splice.lifecycle.restart.RestartResult
import splice.lifecycle.start.DaemonColdStart
import splice.lifecycle.start.LaunchTargets
import splice.lifecycle.units.UpgradeUnits
import splice.lifecycle.upgrade.AutoUpdatePolicy
import splice.lifecycle.upgrade.AutoUpdateSettings
import splice.lifecycle.upgrade.SystemdUpgradeLauncher
import splice.lifecycle.upgrade.UpgradeAuto
import splice.lifecycle.upgrade.UpgradeConfirm
import splice.lifecycle.upgrade.UpgradeRuns
import splice.lifecycle.upgrade.UpgradeVerb
import splice.lifecycle.upgrade.VersionedRestart
import splice.lifecycle.upgrade.aftercare.AftercareStep
import splice.setup.capability.CapabilityAftercare
import splice.storage.config.RunningJar
import splice.storage.config.StatePaths
import splice.terminal.ConsoleConfirm
import splice.topology.BootSettings
import splice.topology.HeldBack
import splice.topology.RetiredSettings
import splice.topology.TopologyLoader
import splice.topology.TopologySnapshot

internal object LifecycleWiring {
    private val output = TerminalOutput(::println)
    private val errors = TerminalOutput(System.err::println)
    private val executable = ExecutableJar("splice/app/Daemon.class", output, errors)
    val jar = RunningJar(executable::path)

    /** The jar an upgrade restarts onto: the install's live jar, which the activation just repointed. The jar this
     *  CLI runs from is the OLD release, so a daemon no unit supervises came back on it (found on a test machine). */
    private fun installedJar(): RunningJar = RunningJar {
        InstallLayout().shareDir(EnvReader(System::getenv)).resolve("splice.jar")
    }

    /** [expectedVersion] is what the restarted daemon must report: this CLI's own, or the release an
     *  upgrade just activated. [waitForCompactions] false skips V4-216's wait (`--now`, upgrade).
     *  An upgrade starts the installed jar and trusts its own mode checks rather than this CLI's catalog. */
    fun restart(
        expectedVersion: String = GATEWAY_VERSION,
        waitForCompactions: Boolean = true,
        target: RestartTarget = RestartTarget.CURRENT_BUILD,
    ): Boolean = restartResult(expectedVersion, waitForCompactions, target) == RestartResult.DONE

    fun restartResult(
        expectedVersion: String = GATEWAY_VERSION,
        waitForCompactions: Boolean = true,
        target: RestartTarget = RestartTarget.CURRENT_BUILD,
        now: Boolean = false,
        waitAll: Boolean = false,
        leaveOutBroken: Boolean = false,
    ): RestartResult {
        val env = EnvReader(System::getenv)
        val (launchJar, checks) = when (target) {
            RestartTarget.CURRENT_BUILD -> jar to BootRead(env).restartChecks()
            RestartTarget.UPGRADE -> installedJar() to RestartChecks(
                BootSettings(RetiredSettings(env)),
                LocalRowBootFindings(env),
            )
        }
        val command = RestartCommand(
            output,
            errors,
            env,
            launchJar,
            repair = ConfigFixOffer(),
            checks = checks,
        )
        val sockets = InstallWiring.listenerSockets(env)
        return command.restart(
            expectedVersion,
            waitForCompactions,
            sockets,
            now = now,
            waitAll = waitAll,
            leaveOutBroken = leaveOutBroken || target == RestartTarget.UPGRADE,
        )
    }

    internal enum class RestartTarget { CURRENT_BUILD, UPGRADE }

    fun ensureDaemon(port: Int): Boolean =
        DaemonColdStart(output, errors, EnvReader(System::getenv), jar).ensureDaemon(port)

    /** `splice start` through the supervisor unit ([DaemonColdStart.startThroughUnit]); null runs the daemon here.
     *  The port is the one [LaunchTargets] reads from the selected splice.toml, the answer the launcher and the
     *  lifecycle owner act on, and reading it installs nothing. A file it cannot read is not a reason to guess the
     *  default port and start a unit there: the daemon here reads the same file before it boots, refuses it with
     *  every finding listed, and starts nothing. */
    fun startThroughUnit(env: EnvReader = EnvReader(System::getenv)): Int? {
        val target = Cancellables.runCatchingCancellable { LaunchTargets(env).read() }
            .onFailure { HandledFailures.record("lifecycle_wiring.start_target", it) }
            .getOrNull() ?: return null
        return DaemonColdStart(output, errors, env, jar).startThroughUnit(target.controlPort, target.stateDir)
    }

    /** `splice upgrade` for the console, in a scope that inherits the daemon's own environment. */
    fun consoleUpgrades(): UpgradeRuns {
        val env = EnvReader(System::getenv)
        return UpgradeRuns(env, SystemdUpgradeLauncher(env))
    }

    /** The daemon's updater over [runs], its policy read from the booted splice.toml at [path] at every look, so an edit
     *  applies to the next one. A file that will not parse skips that look; a switch in it nobody can read is off. */
    fun autoUpdate(runs: UpgradeRuns, path: TopologySnapshot, log: LogSink): UpgradeAuto =
        UpgradeAuto(EnvReader(System::getenv), runs, updateSettings(path, log), log)

    /** The daemon's price table refresh, its copy in [statePaths] and its switch read from the booted splice.toml at
     *  [path] at every look. A daemon with no splice.toml on disk, which is every daemon a test builds, never looks. */
    fun priceRefresh(statePaths: StatePaths, path: TopologySnapshot?, log: LogSink): PriceRefresh =
        PriceRefresh(statePaths.publishedRatesFile, priceRefreshSettings(path, log), log)

    /** `[daemon] refresh_prices` from the splice.toml at [path]: on unless the file says false, or says what nobody can
     *  read. Null, which skips a look, when there is no file or it does not parse. */
    fun priceRefreshSettings(path: TopologySnapshot?, log: LogSink): PriceRefreshSettings = PriceRefreshSettings {
        path?.let { file ->
            Cancellables.runCatchingCancellable { HeldBack(file.read()).daemon() }
                .onFailure {
                    log("[prices] splice.toml unread this look: ${LogSafe.str(SafeFailureText.render(it))}\n")
                }
                .getOrNull()?.let { it.refreshPrices != false }
        }
    }

    /** `[daemon] auto_update` and `update_channel` from the splice.toml at [path], read fresh at every ask. */
    fun updateSettings(path: TopologySnapshot, log: LogSink): AutoUpdateSettings =
        AutoUpdateSettings { policy(path, log) }

    /** The same for a CLI verb: the splice.toml the daemon reads, with nothing logged. */
    fun cliUpdateSettings(): AutoUpdateSettings =
        updateSettings(TopologySnapshot(TopologyLoader.configPath()), LogSink {})

    /** `splice upgrade` for the CLI: what it says and where, the restart onto the version it installed, which does
     *  not wait for compactions, the units it lays again, and the update settings it reads. */
    fun upgradeVerb(includeSeatdAftercare: Boolean = true): UpgradeVerb {
        val env = EnvReader(System::getenv)
        return UpgradeVerb(
            TerminalOutput(::println),
            TerminalOutput(System.err::println),
            env,
            // The upgrade waited for every turn itself (or was told --now): no second wait here.
            VersionedRestart { restart(it, waitForCompactions = false, target = RestartTarget.UPGRADE) },
            UpgradeUnits(InstallWiring.units(env), InstallWiring.daemonUnits(env)),
            cliUpdateSettings(),
            // What the new jar does once its upgrade passed: the maintenance and the "action needed" list.
            CapabilityAftercare(env, AftercareStep { InstallWiring.refreshHub(env) })
                .aftercare(TerminalOutput(::println), includeSeatd = includeSeatdAftercare),
            ask = UpgradeConfirm(ConsoleConfirm()::invoke).takeIf {
                System.console() != null && env("SPLICE_NONINTERACTIVE") != "1"
            },
            planning = UpgradeLeftToPerson(env),
        )
    }

    private fun policy(path: TopologySnapshot, log: LogSink): AutoUpdatePolicy? {
        val daemon = Cancellables.runCatchingCancellable { HeldBack(path.read()).daemon() }
            .onFailure {
                log("[auto-update] splice.toml unread this look: ${LogSafe.str(SafeFailureText.render(it))}\n")
            }
            .getOrNull() ?: return null
        return AutoUpdatePolicy(enabled = daemon.autoUpdate == true, beta = daemon.updateChannel == "beta")
    }
}
