// NEW: v0.4.0 FEATURES.md §5 — `splice upgrade [--to vX] [--now] [--rollback]` — fetch + verify the
// release exactly as install.sh does, stage it under <share>/releases/<version>/, preflight with the
// candidate's own doctor, wait for every head's inflight to reach zero (or --now), repoint the live
// jar, refresh or keep the wrapper (UpgradeWrapper), restart the unit, run doctor. --rollback
// repoints at the previous release, kept until the next successful upgrade. An incompatible setting can be commented
// out with consent, after saving a backup. A version that doesn't serve is put back; new doctor failures are reported.
package splice.lifecycle.upgrade

import splice.core.terminal.ANSWER_NEEDED_EXIT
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
import splice.lifecycle.upgrade.report.UPGRADE_CHECK_FLAG
import splice.lifecycle.upgrade.report.UPGRADE_JSON_FLAG
import splice.lifecycle.upgrade.report.UPGRADE_REPORT_FLAG
import splice.lifecycle.upgrade.report.UpgradePlan
import splice.lifecycle.upgrade.report.UpgradePlanning
import splice.lifecycle.upgrade.report.UpgradeReports
import splice.topology.TopologyLoader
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
    private val ask: UpgradeConfirm? = null,
    /** What upgrading changes on this machine and what it leaves to the person, as the executable reads it. */
    private val planning: UpgradePlanning = UpgradePlanning { UpgradePlan() },
) {
    public fun upgrade(args: List<String>): Int = alone(args) ?: release(args)

    /** The forms that stand alone and touch no release, each exactly as written here: any other word beside one is a
     *  command line nothing wrote. The aftercare is run by the upgrade that just activated this jar, never by hand;
     *  `--auto` keeps it to the maintenance. */
    private fun alone(args: List<String>): Int? = when (args) {
        listOf(UPGRADE_CHECK_FLAG) -> exit(check().answer().also { reports().sayPlan() })
        listOf(UPGRADE_CHECK_FLAG, UPGRADE_JSON_FLAG) -> exit(planned())
        listOf(UPGRADE_REPORT_FLAG) -> exit(reports().show(asJson = false))
        listOf(UPGRADE_REPORT_FLAG, UPGRADE_JSON_FLAG) -> exit(reports().show(asJson = true))
        listOf(AFTERCARE_FLAG) -> exit(cared(auto = false))
        listOf(AFTERCARE_FLAG, AFTERCARE_AUTO_FLAG) -> exit(cared(auto = true))
        else -> null
    }

    private fun check(): UpgradeCheckLine = UpgradeCheckLine(output, env, channel)

    private fun reports(): UpgradeReports =
        UpgradeReports(output, TopologyStatePaths(env).current().upgradeReportFile, planning)

    /** The plan as data. It is the plan that was asked for, so a newest release that could not be read is a null in it
     *  and not a failure. */
    private fun planned(): Boolean {
        val line = check()
        reports().sayPlanJson(line.installed(), line.latest())
        return true
    }

    /** What the upgrade changed is kept and said first; then the maintenance. Neither can undo an upgrade that passed,
     *  so a report that could not be kept is said and fails nothing. */
    private fun cared(auto: Boolean): Boolean {
        Cancellables.runCatchingBestEffort {
            val layout = UpgradeLayout(env)
            reports().keep(layout.pointedVersion(layout.previous), layout.installedVersion())
        }.onFailure {
            output.line("  ! ${"report".padEnd(UPGRADE_PAD)} was not kept (${SafeFailureText.render(it)})")
        }
        return aftercare.run(auto)
    }

    private fun release(args: List<String>): Int {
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
                        DaemonHealth(
                            it.version,
                            it.ok == true,
                            it.process.pid,
                            it.process.launcher,
                            wantsLauncher = it.process.wantsLauncher,
                            switchedOff = it.topology.switchedOff,
                        )
                    }
                },
                servingBuild = { pid -> RollbackBuild.serving(env, port, pid) },
                sockets = units.daemon?.let { ListenerSockets(it, output) },
            ),
            userUnit = settings.supervisorUnit(env),
        )
        val layout = UpgradeLayout(env, units = units.hub, daemonUnits = units.daemon)
        val java = env("SPLICE_UPGRADE_JAVA") ?: ProcessHandle.current().info().command().orElse("java")
        val release = UpgradeRelease(output, JdkUpgradeFetch(), JdkUpgradeProcess(), java, ask = ask)
        return UpgradeCommand(output, env, daemon, java, release, layout = layout).upgrade(args)
    }

    private fun exit(success: Boolean): Int = if (success) 0 else 1
}

internal class UpgradeCommand(
    private val output: TerminalOutput,
    private val env: EnvReader,
    private val daemon: UpgradeDaemon,
    // The JVM that runs the candidate's `version` and `doctor`: this one, unless SPLICE_UPGRADE_JAVA names another
    // (a test points it at a script, so the upgrade can be driven as a process without a second real release).
    private val java: String = "java",
    private val release: UpgradeRelease,
    private val wrapper: UpgradeWrapper = UpgradeWrapper(output, JdkUpgradeProcess()),
    private val layout: UpgradeLayout = UpgradeLayout(env),
) {
    private val activation = UpgradeActivation(output, layout, wrapper)
    private val daemonUnit = UpgradeDaemonUnit(env, output, layout.daemonUnits)
    private val lock = UpgradeLock(layout)
    private val parser = UpgradeArgParser(output)

    fun upgrade(args: List<String>): Int {
        val parsed = parser.parse(args) ?: return parser.usage()
        // --check is answered by the verb (UpgradeCheckLine) before an upgrade is built; here it has nothing to run.
        if (parsed.check) return parser.usage()
        if (parsed.now) output.line("splice: --now is no longer needed; upgrading without waiting")
        val answer = if (parsed.rollback && parsed.to != null) {
            Upgraded.Refused("--rollback takes no --to: it repoints at the previous release only")
        } else {
            lock.held(parsed.rollback) { activate(parsed) }
        }
        return report(answer)
    }

    private fun report(answer: Upgraded<Boolean>): Int = when (answer) {
        is Upgraded.Ok -> if (answer.value) 0 else 1
        is Upgraded.Refused -> {
            output.line("splice upgrade: ${answer.reason}")
            val installed = layout.installedVersion()
            output.line(
                if (answer.changed) {
                    "${RED}not put back$RESET: $installed is what is installed now; splice doctor shows what is off, " +
                        "and splice upgrade --to v<version> installs the release you name"
                } else {
                    "${YELLOW}nothing activated$RESET: $installed stays installed"
                },
            )
            if (answer.choice == null) 1 else ANSWER_NEEDED_EXIT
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
        output.line("${BOLD}splice upgrade$RESET$DIM from $base$RESET")
        val staging = layout.stagingDir()
        // An activated release has been moved out of the stage; whatever else ends this upgrade leaves none behind.
        try {
            return staged(base, staging, a).then { candidate ->
                val questions = UpgradeQuestions(a, release.ask, output)
                release.check(staging.resolve(JAR_ASSET), candidate.version, env, daemon, questions)
                    .then { promote(a, staging, candidate.version, it) }
            }
        } finally {
            layout.discard(staging)
        }
    }

    /** The validated [candidate] in [staging] becomes the release directory, then is activated and the daemon restarted. */
    private fun promote(a: UpgradeArgs, staging: Path, version: String, checks: TargetChecks): Upgraded<Boolean> {
        val installed = layout.installedVersion()
        if (version == installed) {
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
            layout.versionDir(version).then { dir -> move(a, staging, dir, checks, installed) }
        }
    }

    private fun move(
        a: UpgradeArgs,
        staging: Path,
        dir: Path,
        checks: TargetChecks,
        installed: String,
    ): Upgraded<Boolean> {
        val version = dir.fileName.toString()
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
        return unlessReady(dir, aside) {
            release.recordArchive(dir.resolve(JAR_ASSET))
            afterWait(a, checks, dir.resolve(JAR_ASSET))
        }.then {
            val displaced = DisplacedSlot(dir, aside, priorPrevious = layout.pointedVersion(layout.previous))
            activateAndVerify(a, it, installed, displaced)
        }
    }

    /** Runs [step], which comes before the activation: unless it succeeds, refused or thrown out of, [aside] goes back. */
    private inline fun <T> unlessReady(dir: Path, aside: Path?, step: () -> Upgraded<T>): Upgraded<T> {
        var ready = false
        try {
            return step().also { ready = it is Upgraded.Ok }
        } finally {
            if (!ready) layout.settleAside(dir, aside, activated = false)
        }
    }

    private fun activateAndVerify(
        a: UpgradeArgs,
        checks: TargetChecks,
        installed: String,
        displaced: DisplacedSlot,
    ): Upgraded<Boolean> {
        val version = displaced.dir.fileName.toString()
        // A rollback slot carries build metadata (e.g. 0.7.0+rollback.ABC) while its jar still reports the plain
        // version, so read the live jar's reported version when switching out of one (null falls back to build check).
        val from = if ('+' in installed) {
            (release.reportedVersion(layout.liveJar) as? Upgraded.Ok)?.value
        } else {
            installed
        }
        val ready = unlessReady(displaced.dir, displaced.aside) {
            RollbackBuild.target(displaced.dir.resolve(JAR_ASSET), version, from).then { restart ->
                activateWithConfig(version, installed, checks.change).then { Upgraded.Ok(restart) }
            }
        }
        return when (ready) {
            is Upgraded.Refused -> ready
            is Upgraded.Ok -> {
                when (val verdict = finish(ready.value, installed, a, checks)) {
                    is Finished.Passed -> Upgraded.Ok(true).also {
                        layout.markManaged()
                        // Settled and pruned only now: until the new release is confirmed serving and healthy, any
                        // displaced slot and the old previous stay intact so putBack can restore them whole.
                        layout.settleAside(displaced.dir, displaced.aside, activated = true)
                        layout.rejected.forgive(version)
                        layout.prunable().forEach(layout::discard)
                        daemon.aftercare(java, layout.liveJar, a.auto)
                        reportSuccess(verdict)
                    }
                    is Finished.Failed -> {
                        checks.change?.undo()
                        putBack(version, installed, displaced, verdict)
                    }
                }
            }
        }
    }

    private fun afterWait(a: UpgradeArgs, checks: TargetChecks, jar: Path): Upgraded<TargetChecks> {
        if (!a.wait) return Upgraded.Ok(checks)
        if (daemon.waitIdle(a.now)) return checks.afterWait(jar)
        if (!a.auto) {
            output.line("  $YELLOW!$RESET ${"waiting".padEnd(UPGRADE_PAD)} $STILL_BUSY")
            return Upgraded.Refused(STILL_BUSY)
        }
        // The updater restarts at the first moment no turn is in flight, or once the wait is spent.
        val label = "waiting".padEnd(UPGRADE_PAD)
        output.line("  $YELLOW!$RESET $label the wait for turns is spent; auto-update restarts now")
        return checks.afterWait(jar)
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
        return activateAgain(installed, version, displaced.priorPrevious, verdict).then {
            layout.settleAside(displaced.dir, displaced.aside, activated = false)
            if (verdict.releaseAtFault) layout.rejected.recordRefusal(version, output)
            daemonUnit.refresh(layout.liveJar)
            restartRestored(installed, version, verdict)
            output.line("splice upgrade: ${verdict.why}\n$installed is installed.")
            Upgraded.Ok(false)
        }
    }

    /** Puts [installed] back over [failed]; when that fails too, the refusal gives both reasons. */
    private fun activateAgain(
        installed: String,
        failed: String,
        previous: String?,
        verdict: Finished.Failed,
    ): Upgraded<Unit> = when (val back = activation.activate(installed, failed, previous = previous)) {
        is Upgraded.Ok -> back
        is Upgraded.Refused ->
            Upgraded.Refused("${verdict.why}\nputting $installed back failed: ${back.reason}", changed = true)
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
                val questions = UpgradeQuestions(a, release.ask, output)
                release.check(jar, target.version, env, daemon, questions)
                    .then { afterWait(a, it, jar) }
                    .then { rollBackTo(previous, installed, target, a, it) }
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
        checks: TargetChecks,
    ): Upgraded<Boolean> {
        return activateWithConfig(previous, installed, checks.change).then {
            when (val verdict = finish(target, installed, a, checks)) {
                is Finished.Passed -> Upgraded.Ok(true).also {
                    layout.rejected.recordRefusal(installed, output)
                    daemon.aftercare(java, layout.liveJar, auto = true)
                    reportSuccess(verdict)
                }
                is Finished.Failed -> {
                    output.line(
                        "  $RED✗$RESET ${"putting back".padEnd(UPGRADE_PAD)} $installed, " +
                            "since rollback to $previous failed its checks",
                    )
                    checks.change?.undo()
                    activateAgain(installed, previous, previous, verdict).then {
                        daemonUnit.refresh(layout.liveJar)
                        if (verdict.releaseAtFault) restartRestored(installed, target.version, verdict)
                        output.line("splice upgrade: ${verdict.why}\n$installed is installed.")
                        Upgraded.Ok(false)
                    }
                }
            }
        }
    }

    /** Fetch, verify and validate into [staging], which [upgradeTo] removes if this fails; a `--to` that the candidate jar does not confirm is a refusal, not a rename. */
    private fun staged(base: String, staging: Path, a: UpgradeArgs): Upgraded<Staged> {
        val requested = a.to
        // runCatchingCancellable folds I/O and parse failures into a refusal; a refusal the verifier itself
        // answers is already a value.
        return Cancellables.runCatchingCancellable { release.stage(base, staging) }.fold(
            onSuccess = { staged ->
                staged.then { candidate ->
                    layout.confirmVersion(candidate.version, requested)
                        .then { confirmed -> Upgraded.Ok(candidate.copy(version = confirmed)) }
                }
            },
            onFailure = { Upgraded.Refused("staging failed: ${SafeFailureText.render(it)}") },
        )
    }

    private fun activateWithConfig(version: String, from: String, change: ConfigChange?): Upgraded<Unit> {
        val edit = change?.apply(env)
        if (edit is Upgraded.Refused) return edit
        val result = activation.activate(version, from)
        if (result is Upgraded.Refused) change?.undo()
        return result
    }

    private fun finish(target: RestartTarget, from: String, args: UpgradeArgs, checks: TargetChecks): Finished {
        val version = target.version
        val activated = layout.installedVersion()
        val supervisor = daemon.supervisorBefore(layout.liveJar)
        daemonUnit.refresh(layout.liveJar)
        val restart = daemon.restart(layout.liveJar, target, args.now, args.wait)
        val reason = reportRestart(version, restart)
        val crashed = layout.installedVersion() != activated
        if (crashed) {
            val why = "$activated kept crashing, so its launcher put the release before it back"
            return Finished.Failed(true, supervisor, why)
        }
        if (restart is DaemonRestarted.NotReady && !checks.ready) {
            output.line("  $version answers; some heads were already not ready before the change.")
        } else if (restart !is DaemonRestarted.Serving) {
            return Finished.Failed(restart !is DaemonRestarted.StillOld, supervisor, "$version: $reason")
        }
        return compare(version, from, args, checks, supervisor)
    }

    private fun compare(
        version: String,
        from: String,
        args: UpgradeArgs,
        checks: TargetChecks,
        supervisor: SupervisorBefore,
    ): Finished {
        if (!checks.hasDoctor) return Finished.Passed()
        val health = release.health
        val after = health.red(layout.liveJar)
        val warning = health.compare(checks.red, after) ?: return Finished.Passed()
        output.line(warning)
        val questions = UpgradeQuestions(args, release.ask, output)
        val compared = checks.red != null && after != null
        if (compared && !questions.keep(version, from)) {
            return Finished.Failed(true, supervisor, "You chose to restore $from after the health check.")
        }
        val undo = if (args.rollback) "--to v$from" else "--rollback"
        return Finished.Passed("$version is serving and stays. $warning\nTo go back: splice upgrade $undo")
    }

    private fun reportSuccess(result: Finished.Passed) {
        val file = TopologyLoader.configPath(env)
        if (Files.isRegularFile(file)) {
            val lines = try {
                Files.readAllLines(file).count { it.startsWith(CONFIG_ASIDE_PREFIX) }
            } catch (failure: IOException) {
                output.line("  Could not count settings set aside in $file: ${SafeFailureText.render(failure)}")
                0
            }
            if (lines > 0) {
                output.line("  $lines lines set aside in $file. Remove prefixes, then run splice restart.")
            }
        }
        result.note?.let { output.line("splice upgrade: $it") }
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

    private fun reportRestart(version: String, restart: DaemonRestarted): String {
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
        return outcome
    }

    /** What an activated release's checks said: passed, or failed, and whether the release itself is to blame. */
    private sealed class Finished {
        data class Passed(val note: String? = null) : Finished()

        data class Failed(val releaseAtFault: Boolean, val supervisor: SupervisorBefore, val why: String) : Finished()
    }

    /** The pre-activation slot state kept until restart and doctor pass, so putBack restores it whole. */
    private data class DisplacedSlot(val dir: Path, val aside: Path?, val priorPrevious: String?)
}
