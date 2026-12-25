// NEW: v0.4.0 FEATURES.md §5 — the running daemon's side of an upgrade — wait until every head's
// inflight on /api/heads is zero (or --now), restart the user unit when one supervises the daemon
// (any splice.service the host installed) and the plain restart verb otherwise, then CONFIRM: the daemon that
// answers /health must report the version that was just activated. Neither path's exit code is that
// proof — the restart verb polled for the OLD CLI's own version and called a good restart a failure,
// and a unit whose file names the jar but whose daemon was started by hand restarted a JVM that lost
// the daemon lock and exited 0 while the squatter kept serving the old jar (review 2026-09-14).
// Oct 13 (pre-merge review): the version alone is not the proof either. A daemon on the new jar whose heads failed to
// boot answers /health with that version, so the verdict waits for /health's readiness verdict as well.
package splice.lifecycle.upgrade

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.topology.ServerAddress
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.lifecycle.units.DAEMON_UNIT_NAME
import splice.lifecycle.units.ListenerSockets
import splice.lifecycle.upgrade.aftercare.AFTERCARE_AUTO_FLAG
import splice.lifecycle.upgrade.aftercare.AFTERCARE_FLAG
import java.io.IOException
import java.nio.file.Path
import java.util.jar.JarFile

private const val MAX_WAIT_MS = 30L * 60 * 1000
private const val NANOS_PER_MS = 1_000_000L

// why: a restarted daemon answers /health before its heads finish booting, and a head's boot discovers its models over
// the network, so the wait for a ready daemon is a minute (240 looks of 250 ms), not the few seconds a version takes.
private const val CONFIRM_POLLS = 240

private const val CONFIRM_POLL_MS = 250L

/** How long the upgrade waits and how often it looks: for in-flight turns to drain, and for the restarted daemon to
 *  answer. One policy, because a rig that wants speed wants all three fast. */
internal class UpgradePacing(
    val pollMs: Long = INFLIGHT_POLL_MS,
    private val maxWaitMs: Long = MAX_WAIT_MS,
    private val confirmPollMs: Long = CONFIRM_POLL_MS,
) {
    /** True once the idle wait that began at [startNanos] has used up its allowance. */
    fun idleWaitSpent(startNanos: Long): Boolean = (System.nanoTime() - startNanos) / NANOS_PER_MS >= maxWaitMs

    /** The pause between two looks at the in-flight turns. */
    fun pause() = Thread.sleep(pollMs)

    /** The pause between two looks at the restarted daemon. */
    fun confirmPause() = Thread.sleep(confirmPollMs)
}

/** Restarts the daemon the plain way (`splice restart`: stop, then cold start from this shell),
 *  waiting for a daemon that reports [expectedVersion]. The restart verb is app's; it arrives here. */
public fun interface VersionedRestart {
    public operator fun invoke(expectedVersion: String): Boolean
}

/** What /health reports right now: the daemon's version and whether its heads are ready (/health's `ok`). */
internal data class DaemonHealth(
    val version: String?,
    val ready: Boolean,
    val pid: Long? = null,
    val launcher: String? = null,
    /** The only launcher that daemon hands over under; one an upgrade left under an older launcher never does. */
    val wantsLauncher: String? = launcher,
)

internal data class RestartTarget(val version: String, val build: String? = null)

/** Reads /health now, or null when nothing answers. */
internal fun interface DaemonHealthRead {
    operator fun invoke(): DaemonHealth?
}

/** Identifies the build loaded by the daemon with the observed health PID. */
internal fun interface ServingBuildRead {
    operator fun invoke(pid: Long): String?
}

/** The daemon's health, loaded build and socket ownership are independent evidence of recovery. [alive] says whether a
 *  daemon that no longer answers /health still runs. */
internal data class DaemonStatusRead(
    val health: DaemonHealthRead,
    val servingBuild: ServingBuildRead = ServingBuildRead { null },
    val sockets: ListenerSockets? = null,
    val alive: ProcessAlive = HostProcessAlive(),
)

/** Whether systemd supervised this install before activation, and any listener sockets it held then. */
internal data class SupervisorBefore(
    val supervised: Boolean,
    val held: ListenerSockets.Held? = null,
)

/** The outcome of a restart, decided by what answers /health afterwards. */
internal sealed class DaemonRestarted {
    /** The daemon serves the activated version, and /health says its heads are ready. */
    object Serving : DaemonRestarted()

    /** The activated version answers, but /health never said its heads were ready. */
    object NotReady : DaemonRestarted()

    /** A daemon answers, but with another version: the restart did not reach the one serving. */
    data class StillOld(val version: String) : DaemonRestarted()

    /** Nothing answers /health after the restart. */
    object NotAnswering : DaemonRestarted()

    /** A version match without proof that the restored build is answering. */
    object UnverifiedBuild : DaemonRestarted()

    /** The previously supervised installation could not be restored as it was. */
    data class RecoveryFailed(val reason: String) : DaemonRestarted()
}

// The CLI reports an unknown command with exit 2.
private const val UNKNOWN_VERB = 2

internal class UpgradeDaemon(
    private val output: TerminalOutput,
    private val process: UpgradeProcess,
    private val inflight: UpgradeInflight,
    private val restartVerb: VersionedRestart,
    private val status: DaemonStatusRead,
    private val pacing: UpgradePacing = UpgradePacing(),
    /** V4-176: the unit that supervises this install, by name, from the knob layer. splice does not
     *  own it and cannot assume one is there — an absent or inactive unit is the "started by hand"
     *  arm below, which the restart verb handles. Hardcoding the name made a box whose packager
     *  called the unit something else look permanently unsupervised. */
    userUnit: String,
) {
    private val unit = UpgradeUnit(userUnit, process)

    /** True only when every head reports zero turns, or no daemon exists at all. A read that cannot
     *  see the turns (key, timeout, shape) is waited out like a busy one and then refused: an unknown
     *  count is never treated as zero. False leaves the candidate staged. */
    fun waitIdle(now: Boolean): Boolean {
        if (now) return true
        val start = System.nanoTime()
        var read = inflight()
        while (!idle(read) && !pacing.idleWaitSpent(start)) {
            output.line("  ${"waiting".padEnd(UPGRADE_PAD)} ${describe(read)}")
            pacing.pause()
            read = inflight()
        }
        if (read is InflightRead.Unknown) {
            output.line("  ${"waiting".padEnd(UPGRADE_PAD)} ${describe(read)}; not activating")
        }
        return idle(read)
    }

    private fun idle(read: InflightRead): Boolean =
        read is InflightRead.NoDaemon || (read as? InflightRead.Count)?.turns == 0

    private fun describe(read: InflightRead): String = when (read) {
        is InflightRead.Count -> "${read.turns} turn(s) in flight; restarting when they finish"
        is InflightRead.Unknown -> "in-flight count unknown (${read.reason})"
        InflightRead.NoDaemon -> "no daemon running"
    }

    /** The user unit when one supervises THIS install (UpgradeUnit), else the restart verb,
     *  whose stop is the only one that reaches a daemon started by hand. Whatever ran, the verdict is
     *  /health's: it must report [version] and say its heads are ready.
     *
     *  V4-220: the release activated AFTER [waitIdle], and a compaction that started meanwhile is the one
     *  turn a restart must not cut, so either path first takes the wait the console's restart and `splice
     *  restart` take (CompactionWait). A unit restarts whole when its launcher is not the one just activated or the
     *  next daemon does not take over, and that restart waits for every compaction. [now] skips it, as `--now` skips
     *  [waitIdle]. */
    fun restart(liveJar: Path, target: RestartTarget, now: Boolean, waitAll: Boolean = false): DaemonRestarted {
        val supervises = unit.supervises(liveJar)
        if (!now) {
            awaitCompactions(
                when {
                    waitAll -> CompactionWaitMode.ALL_REQUESTED
                    !supervises -> CompactionWaitMode.ALL_NO_UNIT
                    handsOver(liveJar, status.health()) -> CompactionWaitMode.STOPS_WHOLE_ONLY
                    else -> CompactionWaitMode.ALL_REQUESTED
                },
            )
        }
        return replace(liveJar, target, supervises, now)
    }

    private fun awaitCompactions(mode: CompactionWaitMode) =
        CompactionWait(output, inflight, pacing.pollMs).await(mode)

    private fun replace(liveJar: Path, target: RestartTarget, supervised: Boolean, now: Boolean): DaemonRestarted {
        val current = status.health()
        if (!supervised) {
            restartVerb(target.version)
        } else {
            if (handsOver(liveJar, current) && unit.roll()) {
                val rolled = confirm(target, before = current?.pid, requireNewPid = true)
                if (rolled is DaemonRestarted.Serving) return rolled
            }
            if (!now) awaitWhatTheUnitCuts(current?.pid)
            unit.restart()
        }
        return confirm(target, target.build?.let { current?.pid })
    }

    /** The unit's restart stops every daemon under it: the one that serves now, and [before] when it handed over to
     *  that one and is still finishing its answers. */
    private fun awaitWhatTheUnitCuts(before: Long?) {
        RetiredDaemonWait(output, status.alive, pacing.pollMs).await(before, status.health()?.pid)
        awaitCompactions(CompactionWaitMode.ALL_REQUESTED)
    }

    /** Whether the unit's launcher can start the activated release beside the daemon [current] reports, and that daemon
     *  gives way to it: only a launcher of both builds, the one beside [liveJar] and the daemon's own, can. */
    private fun handsOver(liveJar: Path, current: DaemonHealth?): Boolean {
        val launcher = current?.takeIf { it.pid != null }?.launcher ?: return false
        return launcher == current.wantsLauncher && launcher == unit.shimVersion(liveJar)
    }

    /** Why no daemon started now would serve: systemd holds the team server's socket on another address than [listen],
     *  which every boot refuses. Null when an upgrade may go on, as one always may for an install that splice.service
     *  does not run: those sockets are another install's. */
    fun movedServer(liveJar: Path, listen: ServerAddress?): String? = status.sockets?.movedServer(listen)
        ?.takeIf { unit.userUnit == DAEMON_UNIT_NAME && unit.namesInstall(liveJar) }
        ?.let { "$it, then this command again" }

    fun supervisorBefore(liveJar: Path): SupervisorBefore {
        val supervised = unit.supervises(liveJar)
        val held = if (supervised && unit.userUnit == DAEMON_UNIT_NAME) status.sockets?.held() else null
        return SupervisorBefore(supervised, held)
    }

    /** A refused candidate can take down its supervisor and every socket that started it. An ordinary
     *  cold start would then leave systemd down or skip listener handover while a self-bound JVM passes /health. */
    fun restore(liveJar: Path, target: RestartTarget, before: SupervisorBefore): DaemonRestarted {
        if (!before.supervised) return restart(liveJar, target, now = true)
        if (!unit.namesInstall(liveJar)) {
            return DaemonRestarted.RecoveryFailed(
                "could not confirm ${unit.userUnit} still runs this install; " +
                    "left the service untouched. Check systemctl --user cat ${unit.userUnit} before restarting",
            )
        }
        val restored = if (before.held?.prepare() == true) {
            val current = status.health()
            unit.start()
            confirm(target, target.build?.let { current?.pid })
        } else {
            if (!unit.active()) unit.resetFailed()
            replace(liveJar, target, supervised = true, now = true)
        }
        val missing = before.held?.missing().orEmpty()
        return if (restored is DaemonRestarted.Serving && missing.isNotEmpty()) {
            DaemonRestarted.RecoveryFailed(
                "serves ${target.version}, but socket activation was not restored for ${missing.joinToString()}; " +
                    "check systemctl --user status ${missing.first()}, then run splice restart from a terminal",
            )
        } else {
            restored
        }
    }

    private fun confirm(
        target: RestartTarget,
        before: Long?,
        requireNewPid: Boolean = false,
    ): DaemonRestarted {
        var seen: DaemonHealth? = null
        repeat(CONFIRM_POLLS) {
            seen = status.health()
            val verdict = seen?.let { confirmedReady(it, target, before, requireNewPid) }
            if (verdict != null) return verdict
            pacing.confirmPause()
        }
        val last = seen?.version
        return when {
            last == target.version && seen.ready -> DaemonRestarted.UnverifiedBuild
            last == target.version -> DaemonRestarted.NotReady
            last != null -> DaemonRestarted.StillOld(last)
            else -> DaemonRestarted.NotAnswering
        }
    }

    private fun confirmedReady(
        seen: DaemonHealth,
        target: RestartTarget,
        before: Long?,
        requireNewPid: Boolean,
    ): DaemonRestarted? {
        val ready = seen.version == target.version && seen.ready
        val expectedBuild = target.build
        val pid = seen.pid?.takeIf { it != before }
        return when {
            !ready -> null
            requireNewPid && pid == null -> null
            expectedBuild == null -> DaemonRestarted.Serving
            pid == null -> null
            status.servingBuild(pid) == expectedBuild -> DaemonRestarted.Serving
            else -> DaemonRestarted.UnverifiedBuild
        }
    }

    /** Older jars report an unknown verb with exit 2. Only an unmarked legacy release can omit this step.
     *  What the install said is passed on: aftercare finds seatd current by then and says nothing. */
    fun requireSeatd(java: String, jar: Path): Upgraded<Unit> {
        val result = process(listOf(java, "-jar", jar.toString(), "require-seatd"), false)
        if (result.code == 0) {
            result.stdout.lines().filter(String::isNotBlank).forEach(output::line)
            return Upgraded.Ok(Unit)
        }
        if (result.code == UNKNOWN_VERB && legacyRuntime(jar)) return Upgraded.Ok(Unit)
        return Upgraded.Refused("seatd is required. " + result.stdout.trim().ifBlank { "Run splice setup --update." })
    }

    private fun legacyRuntime(jar: Path): Boolean = try {
        JarFile(jar.toFile()).use { it.getJarEntry("seatd-required") == null }
    } catch (failure: IOException) {
        HandledFailures.record("upgrade.read_runtime", failure)
        false
    }

    /** The release's own doctor runs against the live jar. */
    fun doctor(java: String, jar: Path): Boolean =
        process(listOf(java, "-jar", jar.toString(), "doctor"), true).code == 0

    /** The release's own aftercare (UpgradeAftercare), on the live jar: its lines are said when it ran; a jar that has
     *  no aftercare (an older release, after `--to` went back) answers with its usage and nothing is said. */
    fun aftercare(java: String, jar: Path, auto: Boolean, interactive: Boolean = System.console() != null) {
        val command = listOf(java, "-jar", jar.toString(), "upgrade", AFTERCARE_FLAG) +
            listOfNotNull(AFTERCARE_AUTO_FLAG.takeIf { auto })
        val inherit = !auto && interactive
        val ran = process(command, inherit)
        if (!inherit) {
            val said = ran.stdout.trimEnd('\n')
            if (ran.code == 0 && said.isNotEmpty()) said.lines().forEach(output::line)
        }
    }
}

/** The published 0.7.0 has this stamp in its class bytes and reports it from the loaded class.
 * A digest of the live path is not evidence of what the JVM answering the request loaded. */
internal object RollbackBuild {
    private const val STAMP = "splice/app/ApplicationArtifactFingerprint.class"

    // why: ApplicationArtifactFingerprint.class is a small generated constant class (~400 B); 8 KiB caps malformed jars.
    private const val MAX_STAMP_BYTES = 8_192

    // Classfile CONSTANT_Utf8 tag, two-byte big-endian length, and the generator's SHA-256 literal.
    private val stamp = Regex("\u0001\u0000@([0-9a-f]{64})")

    fun target(jar: Path, version: String, fromVersion: String?): Upgraded<RestartTarget> =
        if (fromVersion == null || version == fromVersion) {
            expected(jar).then { Upgraded.Ok(RestartTarget(version, it)) }
        } else {
            Upgraded.Ok(RestartTarget(version))
        }

    fun expected(jar: Path): Upgraded<String> {
        val value = try {
            JarFile(jar.toFile()).use(::readStamp)
        } catch (failure: IOException) {
            HandledFailures.record("rollback_build.read_stamp", failure)
            null
        }
        return value?.let { Upgraded.Ok("compiled-artifact-inputs-sha256:$it") }
            ?: Upgraded.Refused("cannot identify the saved build in $jar; not activating it")
    }

    private fun readStamp(archive: JarFile): String? {
        val entry = archive.getJarEntry(STAMP)?.takeIf { it.size in 1L..MAX_STAMP_BYTES.toLong() } ?: return null
        val bytes = archive.getInputStream(entry).use { it.readNBytes(MAX_STAMP_BYTES + 1) }
        return stamp.findAll(bytes.toString(Charsets.ISO_8859_1)).singleOrNull()?.groupValues?.get(1)
    }

    fun serving(env: EnvReader, port: Int, pid: Long): String? {
        val key = (MgmtKeyFile().read(env) as? MgmtKeyRead.Present)?.key ?: return null
        val reply = ControlPlaneClient.send("http://127.0.0.1:$port/api/perf/instrumentation/status", "GET", key)
        if (reply == null || reply.status !in ControlPlaneClient.OK_RANGE) return null
        return Cancellables.runCatchingCancellable {
            val status = Json.parseToJsonElement(reply.body) as? JsonObject
            if (JsonScalars.long(status, "process_id") == pid) {
                JsonScalars.str(status?.get("identity") as? JsonObject, "build")
            } else {
                null
            }
        }.onFailure { HandledFailures.record("rollback_build.read_serving", it) }.getOrNull()
    }
}
