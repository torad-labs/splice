// NEW: v0.4.0 FEATURES.md §5 — `splice upgrade [--to vX] [--now] [--rollback]` — fetch + verify the
// release exactly as install.sh does, stage it under <share>/releases/<version>/, preflight with the
// candidate's own doctor, wait for every head's inflight to reach zero (or --now), repoint the live
// jar, refresh or keep the wrapper (UpgradeWrapper), restart the unit, run doctor. --rollback
// repoints at the previous release, kept until the next successful upgrade. Config and credentials
// live elsewhere and are never touched; a refusal at any step leaves the previous release active.
// Oct 13: an activated release that does not come up serving and ready, or whose doctor is red, is
// put back the same way, and the release it put back, like the one --rollback leaves, is recorded as refused
// (UpgradeLayout.rejected) so the updater does not install it again.
package splice.lifecycle.upgrade

import splice.core.terminal.BOLD
import splice.core.terminal.DIM
import splice.core.terminal.GREEN
import splice.core.terminal.RED
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.terminal.YELLOW
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonProbe
import splice.daemonclient.DaemonSettings
import splice.lifecycle.units.ListenerSockets
import splice.lifecycle.units.UpgradeDaemonUnit
import splice.lifecycle.units.UpgradeUnits
import splice.lifecycle.upgrade.aftercare.AFTERCARE_AUTO_FLAG
import splice.lifecycle.upgrade.aftercare.AFTERCARE_FLAG
import splice.lifecycle.upgrade.aftercare.UpgradeAftercare
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

// why: the wait for turns is bounded, and the person it gives up on needs both ways forward in one line.
private const val STILL_BUSY = "turns still in flight after the wait; let them finish and run the same " +
    "command again, or add --now to restart anyway"

/** `splice upgrade` as app runs it: the local daemon resolved from [env] through the daemon client —
 *  control port and supervisor unit as the daemon itself resolves them, [errors] taking the one
 *  diagnostic that resolution can raise (an unreadable splice.toml) — and [restart], which is
 *  `splice restart`, app's verb. */
public class UpgradeVerb(
    private val output: TerminalOutput,
    private val errors: TerminalOutput,
    private val env: EnvReader,
    private val restart: VersionedRestart,
    /** The systemd units on Linux: the MCP hub's (for front reload) and splice's own folder (for `splice.service`). */
    private val units: UpgradeUnits = UpgradeUnits(),
    /** splice.toml's update channel, which `--check` follows. */
    private val channel: AutoUpdateSettings = AutoUpdateSettings { null },
    /** What the NEW jar does once its upgrade passed (`splice upgrade --aftercare`): the executable's maintenance and
     *  its list of what is not set up yet. */
    private val aftercare: UpgradeAftercare = UpgradeAftercare(output),
) {
    public fun upgrade(args: List<String>): Boolean {
        if (args == listOf("--check")) return UpgradeCheckLine(output, env, channel).answer()
        // Run by the upgrade that just activated this jar, never by hand: `--auto` keeps it to the maintenance alone.
        // Exactly `--aftercare` or `--aftercare --auto`: any other word after it is a command line nothing wrote.
        val aftercareAuto = when (args) {
            listOf(AFTERCARE_FLAG) -> false
            listOf(AFTERCARE_FLAG, AFTERCARE_AUTO_FLAG) -> true
            else -> null
        }
        if (aftercareAuto != null) return aftercare.run(auto = aftercareAuto)
        val settings = DaemonSettings(errors)
        val port = settings.controlPort(env)
        val daemon = UpgradeDaemon(
            output,
            JdkUpgradeProcess(),
            JdkUpgradeInflight(env, port),
            restart,
            status = DaemonStatusRead(
                health = {
                    DaemonProbe.healthView(port)?.let {
                        val process = it.process
                        DaemonHealth(it.version, it.ok == true, process.pid, process.launcher, process.wantsLauncher)
                    }
                },
                servingBuild = { pid -> RollbackBuild.serving(env, port, pid) },
                sockets = units.daemon?.let { ListenerSockets(it, output) },
            ),
            userUnit = settings.supervisorUnit(env),
        )
        val layout = UpgradeLayout(env, units = units.hub, daemonUnits = units.daemon)
        return UpgradeCommand(output, env, daemon, layout = layout).upgrade(args)
    }
}

internal class UpgradeCommand(
    private val output: TerminalOutput,
    private val env: EnvReader,
    private val daemon: UpgradeDaemon,
    // The JVM that runs the candidate's `version` and `doctor`: this one, unless SPLICE_UPGRADE_JAVA names another
    // (a test points it at a script, so the upgrade can be driven as a process without a second real release).
    private val java: String = env("SPLICE_UPGRADE_JAVA") ?: ProcessHandle.current().info().command().orElse("java"),
    private val release: UpgradeRelease =
        UpgradeRelease(output, JdkUpgradeFetch(), JdkUpgradeProcess(), java, terminal = System.console() != null),
    private val wrapper: UpgradeWrapper = UpgradeWrapper(output, JdkUpgradeProcess()),
    private val layout: UpgradeLayout = UpgradeLayout(env),
) {
    private val activation = UpgradeActivation(output, layout, wrapper)
    private val daemonUnit = UpgradeDaemonUnit(env, output, layout.daemonUnits)
    private val lock = UpgradeLock(layout)
    private val parser = UpgradeArgParser(output)

    fun upgrade(args: List<String>): Boolean {
        val parsed = parser.parse(args) ?: return parser.usage()
        // --check is answered by the verb (UpgradeCheckLine) before an upgrade is built; here it has nothing to run.
        if (parsed.check) return parser.usage()
        if (parsed.now) output.line("splice: --now is no longer needed; upgrading without waiting")
        val answer = if (parsed.rollback && parsed.to != null) {
            Upgraded.Refused("--rollback takes no --to: it repoints at the previous release only")
        } else {
            lock.held { activate(parsed) }
        }
        return when (answer) {
            is Upgraded.Ok -> answer.value
            is Upgraded.Refused -> {
                output.line("splice upgrade: ${answer.reason}")
                output.line("${YELLOW}nothing activated$RESET: ${layout.installedVersion()} stays installed")
                false
            }
        }
    }

    private fun activate(a: UpgradeArgs): Upgraded<Boolean> {
        val moved = daemon.movedServer(layout.liveJar, TopologyStatePaths(env).onDisk()?.server?.address)
        return when {
            moved != null -> Upgraded.Refused(moved)
            a.rollback -> rollback(a)
            else -> upgradeTo(a)
        }
    }

    private fun upgradeTo(a: UpgradeArgs): Upgraded<Boolean> {
        val requested = a.to?.let { layout.versionDir(it.removePrefix("v")) }
        if (requested is Upgraded.Refused) return requested
        val base = ReleaseUrls.base(a.to, env("SPLICE_RELEASE_BASE_URL"), env)
        output.line("${BOLD}splice upgrade$RESET$DIM: from $base$RESET")
        val staging = layout.stagingDir()
        return staged(base, staging, a).then { candidate -> promote(a, staging, candidate) }
    }

    /** The validated [candidate] in [staging] becomes the release directory, then is activated and the daemon restarted. */
    private fun promote(a: UpgradeArgs, staging: Path, candidate: Staged): Upgraded<Boolean> {
        val version = candidate.version
        val installed = layout.installedVersion()
        if (version == installed) {
            layout.discard(staging)
            output.line("  ${"version".padEnd(UPGRADE_PAD)} $version is already installed")
            return Upgraded.Ok(true)
        }
        return layout.ensureCurrentRecorded().then { saved ->
            saved?.let {
                output.line(
                    "  a flat install's live launcher is kept as splice-launch.edited, " +
                        "because splice cannot tell whether it was edited; saved at $it",
                )
            }
            layout.versionDir(version).then { dir -> move(a, staging, dir, candidate, installed) }
        }
    }

    private fun move(
        a: UpgradeArgs,
        staging: Path,
        dir: Path,
        candidate: Staged,
        installed: String,
    ): Upgraded<Boolean> {
        val version = candidate.version
        if (!Files.isDirectory(staging)) {
            return Upgraded.Refused("the staged release at $staging disappeared (another upgrade running?); rerun")
        }
        // A folder already under this name may be the one `previous` selects: it is renamed away, not deleted, and goes
        // back if this upgrade does not activate, so a failure leaves each pointer naming the build it named.
        val aside = layout.setAside(dir)
        try {
            Files.move(staging, dir, StandardCopyOption.ATOMIC_MOVE)
        } catch (failure: IOException) {
            layout.settleAside(dir, aside, activated = false)
            throw failure
        }
        output.line("  $GREEN✓$RESET ${"staged".padEnd(UPGRADE_PAD)} $version -> $dir")
        release.recordArchive(dir.resolve(JAR_ASSET))
        if (!waitIfRequested(a)) {
            layout.settleAside(dir, aside, activated = false)
            return Upgraded.Ok(false)
        }
        val displaced = DisplacedSlot(dir, aside, priorPrevious = layout.pointedVersion(layout.previous))
        return activateAndVerify(a, version, installed, displaced)
    }

    private fun activateAndVerify(
        a: UpgradeArgs,
        version: String,
        installed: String,
        displaced: DisplacedSlot,
    ): Upgraded<Boolean> {
        // A rollback slot carries build metadata (e.g. 0.7.0+rollback.ABC) while its jar still reports the plain
        // version, so read the live jar's reported version when switching out of one (null falls back to build check).
        val from = if ('+' in installed) {
            (release.reportedVersion(layout.liveJar) as? Upgraded.Ok)?.value
        } else {
            installed
        }
        val ready = RollbackBuild.target(displaced.dir.resolve(JAR_ASSET), version, from)
            .then { restart ->
                daemon.requireSeatd(java, displaced.dir.resolve(JAR_ASSET)).then {
                    activation.activate(version, installed).then { Upgraded.Ok(restart) }
                }
            }
        return when (ready) {
            is Upgraded.Refused -> ready.also { layout.settleAside(displaced.dir, displaced.aside, activated = false) }
            is Upgraded.Ok -> {
                when (val verdict = finish(ready.value, installed, a.now, a.wait)) {
                    is Finished.Passed -> Upgraded.Ok(true).also {
                        layout.markManaged()
                        // Settled and pruned only now: until the new release is confirmed serving and healthy, any
                        // displaced slot and the old previous stay intact so putBack can restore them whole.
                        layout.settleAside(displaced.dir, displaced.aside, activated = true)
                        layout.rejected.forgive(version)
                        layout.prunable().forEach(layout::discard)
                        daemon.aftercare(java, layout.liveJar, a.auto)
                    }
                    is Finished.Failed -> putBack(version, installed, displaced, verdict)
                }
            }
        }
    }

    private fun waitIfRequested(a: UpgradeArgs): Boolean {
        if (!a.wait || daemon.waitIdle(a.now)) return true
        if (!a.auto) {
            output.line("  $YELLOW!$RESET ${"waiting".padEnd(UPGRADE_PAD)} $STILL_BUSY")
            return false
        }
        // The updater restarts at the first moment no turn is in flight, or once the wait is spent.
        val label = "waiting".padEnd(UPGRADE_PAD)
        output.line("  $YELLOW!$RESET $label the wait for turns is spent; auto-update restarts now")
        return true
    }

    /** [version] was activated and failed its checks: [installed] is activated again with its original `previous`,
     *  any displaced folder restored, and restarted at once, since the wait for turns was already taken. A release
     *  that came up and failed, or that its launcher gave up on, is recorded as refused; one that never reached the
     *  daemon serving (another one still answers, a daemon started by hand) is not its own fault. */
    private fun putBack(
        version: String,
        installed: String,
        displaced: DisplacedSlot,
        verdict: Finished.Failed,
    ): Upgraded<Boolean> {
        output.line("  $RED✗$RESET ${"putting back".padEnd(UPGRADE_PAD)} $installed, since $version failed its checks")
        return activation.activate(installed, version, previous = displaced.priorPrevious).then {
            layout.settleAside(displaced.dir, displaced.aside, activated = false)
            if (verdict.releaseAtFault) layout.rejected.recordRefusal(version, output)
            daemonUnit.refresh(layout.liveJar)
            restartRestored(installed, version, verdict)
            Upgraded.Ok(false)
        }
    }

    private fun rollback(a: UpgradeArgs): Upgraded<Boolean> {
        val previous = layout.pointedVersion(layout.previous)
            ?: return Upgraded.Refused("no previous release to roll back to")
        val installed = layout.installedVersion()
        output.line("${BOLD}splice upgrade --rollback$RESET$DIM: $installed -> $previous$RESET")
        return layout.versionDir(previous).then { dir ->
            val jar = dir.resolve(JAR_ASSET)
            // A broken current jar must not prevent rolling back to an identifiable saved build.
            val from = (release.reportedVersion(layout.liveJar) as? Upgraded.Ok)?.value
            target(jar, from).then { target ->
                release.configRefusal(jar, target.version) ?: rollBackTo(previous, installed, target, a)
            }
        }
    }

    private fun target(jar: Path, fromVersion: String?): Upgraded<RestartTarget> =
        release.reportedVersion(jar).then { version -> RollbackBuild.target(jar, version, fromVersion) }

    private fun rollBackTo(
        previous: String,
        installed: String,
        target: RestartTarget,
        a: UpgradeArgs,
    ): Upgraded<Boolean> {
        if (a.wait && !daemon.waitIdle(a.now)) {
            output.line("  $YELLOW!$RESET ${"waiting".padEnd(UPGRADE_PAD)} $STILL_BUSY; nothing changed")
            return Upgraded.Ok(false)
        }
        val runtime = daemon.requireSeatd(java, layout.previous.resolve(JAR_ASSET))
        if (runtime is Upgraded.Refused) return runtime
        return activation.activate(previous, installed).then {
            when (val verdict = finish(target, installed, a.now, a.wait)) {
                is Finished.Passed -> Upgraded.Ok(true).also {
                    layout.rejected.recordRefusal(installed, output)
                    daemon.aftercare(java, layout.liveJar, auto = true)
                }
                is Finished.Failed -> {
                    output.line(
                        "  $RED✗$RESET ${"putting back".padEnd(UPGRADE_PAD)} $installed, " +
                            "since rollback to $previous failed its checks",
                    )
                    activation.activate(installed, previous, previous = previous).then {
                        daemonUnit.refresh(layout.liveJar)
                        if (verdict.releaseAtFault) restartRestored(installed, target.version, verdict)
                        Upgraded.Ok(false)
                    }
                }
            }
        }
    }

    /** Fetch, verify and validate into [staging]; ANY failure after the first byte removes the staging
     *  directory, and a `--to` that the candidate jar does not confirm is a refusal, not a rename. */
    private fun staged(base: String, staging: Path, a: UpgradeArgs): Upgraded<Staged> {
        val requested = a.to
        // runCatchingCancellable folds I/O and parse failures into a refusal; a refusal the verifier itself
        // answers is already a value, so the cleanup below sees either one.
        val answer = Cancellables.runCatchingCancellable { release.stage(base, staging, repair = !a.auto) }.fold(
            onSuccess = { staged ->
                staged.then { candidate ->
                    layout.confirmVersion(candidate.version, requested)
                        .then { confirmed -> Upgraded.Ok(candidate.copy(version = confirmed)) }
                }
            },
            onFailure = { Upgraded.Refused("staging failed: ${SafeFailureText.render(it)}") },
        )
        if (answer is Upgraded.Refused) layout.discard(staging)
        return answer
    }

    /** Restarts on [version], then runs the live jar's doctor: it passes only when /health serves [version] with its
     *  heads ready AND the doctor is green. Both verdicts count; neither is only printed. */
    private fun finish(target: RestartTarget, from: String, now: Boolean, waitAll: Boolean): Finished {
        val version = target.version
        val activated = layout.installedVersion()
        val supervisor = daemon.supervisorBefore(layout.liveJar)
        daemonUnit.refresh(layout.liveJar)
        val restart = daemon.restart(layout.liveJar, target, now, waitAll)
        reportRestart(version, restart)
        output.line("")
        val green = daemon.doctor(java, layout.liveJar)
        if (!green) output.line("  $RED✗$RESET ${"doctor".padEnd(UPGRADE_PAD)} red on $version (from $from)")
        val passed = restart is DaemonRestarted.Serving && green
        // The launcher puts the release before it back once this one has crashed over and over, and that older daemon
        // is then the one that answers.
        val crashed = layout.installedVersion() != activated
        if (crashed) {
            val label = "crashed".padEnd(UPGRADE_PAD)
            output.line("  $RED✗$RESET $label $activated kept crashing, so its launcher put the release before it back")
        }
        val atFault = crashed || restart !is DaemonRestarted.StillOld
        return if (passed) Finished.Passed else Finished.Failed(atFault, supervisor)
    }

    private fun restartRestored(installed: String, from: String, verdict: Finished.Failed) {
        when (val restored = target(layout.liveJar, from)) {
            is Upgraded.Ok -> reportRestart(
                restored.value.version,
                daemon.restore(layout.liveJar, restored.value, verdict.supervisor),
            )
            is Upgraded.Refused -> output.line(
                "  restored $installed on disk but could not verify it: ${restored.reason}",
            )
        }
    }

    private fun reportRestart(version: String, restart: DaemonRestarted) {
        val glyph = if (restart is DaemonRestarted.Serving) "$GREEN✓$RESET" else "$RED✗$RESET"
        val outcome = when (restart) {
            DaemonRestarted.Serving -> "restarted, serving $version"
            DaemonRestarted.UnverifiedBuild ->
                "could not confirm the saved build in the serving daemon; run: splice restart"
            DaemonRestarted.NotReady -> "serves $version, but /health never said its heads were ready"
            is DaemonRestarted.StillOld ->
                "still serves ${restart.version} (a daemon started by hand?); run: splice restart"
            DaemonRestarted.NotAnswering -> "did not answer after the restart; run: splice restart"
            is DaemonRestarted.RecoveryFailed -> restart.reason
        }
        output.line("  $glyph ${"daemon".padEnd(UPGRADE_PAD)} $outcome")
    }

    /** What an activated release's checks said: passed, or failed, and whether the release itself is to blame. */
    private sealed class Finished {
        object Passed : Finished()

        data class Failed(val releaseAtFault: Boolean, val supervisor: SupervisorBefore) : Finished()
    }

    /** The pre-activation slot state kept until restart and doctor pass, so putBack restores it whole. */
    private data class DisplacedSlot(val dir: Path, val aside: Path?, val priorPrevious: String?)
}
