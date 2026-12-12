// NEW: cold-start argv + the ensureDaemon composer. Health probes live in
// DaemonHealth.kt; spawn/jar/boot-tail live in DaemonSpawn.kt; the unit-first ROUTE (V4-190)
// lives in SupervisedStart.kt. In features/lifecycle since LAYOUT-01: [DaemonColdStart] is the one
// public entry, shared by `splice dashboard` and `splice restart` (the only verbs that cold-start;
// status and doctor only probe). daemon-boot.log is named HERE so JW-01 stays anchored on this
// file. The daemon's JVM options are
// splice-launch's alone (SPLICE_JVM_OPTS there): this cold start runs the daemon through it.
package splice.lifecycle.start

import splice.core.GATEWAY_VERSION
import splice.core.SHIM_VERSION
import splice.core.terminal.TerminalOutput
import splice.daemonclient.BoundDaemon
import splice.daemonclient.DaemonHealth
import java.nio.file.Path
import java.time.Duration

internal class DaemonLaunch(
    private val output: TerminalOutput,
    private val health: DaemonHealth,
    private val spawn: DaemonSpawn,
    private val supervised: SupervisedStart,
    private val startupPolls: Int = STARTUP_POLLS,
) {

    /** The cold-start command as argv. The jar and logs dir ride as positional $1/$2 DATA, never
     *  interpolated into the script text: an apostrophe in the install path ("/home/o'brien")
     *  broke out of the old single-quoted literal and the cold start died on a shell parse error
     *  (review #94, F149). The daemon starts through the splice-launch installed beside the jar, as
     *  `splice daemon`, so its JVM options are the launcher's: one set for the unit, the shell's cold start
     *  and this one (Oct 19, 2026; this file carried a third copy, still at the 2 GB heap that threw
     *  OutOfMemoryError on Oct 2, and none of the OutOfMemoryError exit and dump flags). A jar with no
     *  launcher beside it (a build tree) starts on plain `java` with `${SPLICE_JVM_OPTS}`. */
    internal fun daemonLaunchArgv(jar: Path, logsDir: Path): List<String> =
        listOf(
            "sh",
            "-c",
            // JW-01: the spawned JVM's output lands in daemon-boot.log (rolled at 1MB, one
            // generation), never /dev/null; an unwritable logs dir degrades the redirect
            // instead of breaking the launch. V4-258: [BOOT_LOG_FLAG] tells the daemon its stderr
            // is that file, so daemon.log's lines are not copied into it.
            // This daemon is not a child of the supervisor that started the calling shell's ancestor.
            "unset SPLICE_GENERATIONS SPLICE_SUCCEEDS; L=\"\$2\"; " +
                "B=\"\$L/daemon-boot.log\"; mkdir -p \"\$L\" 2>/dev/null; " +
                "[ -f \"\$B\" ] && [ \"\$(wc -c <\"\$B\" 2>/dev/null || echo 0)\" -gt 1048576 ] " +
                "&& mv -f \"\$B\" \"\$B.1\" 2>/dev/null; " +
                "S=\"\$(dirname -- \"\$1\")/splice-launch\"; " +
                "if [ -x \"\$S\" ]; then set -- env SPLICE_HEAD=splice SPLICE_JAR=\"\$1\" \"\$S\" daemon; " +
                "else set -- java \$SPLICE_JVM_OPTS -jar \"\$1\" daemon; fi; " +
                "if ( : >>\"\$B\" ) 2>/dev/null; then " +
                "nohup \"\$@\" $BOOT_LOG_FLAG >>\"\$B\" 2>&1 & " +
                "else nohup \"\$@\" >/dev/null 2>&1 & fi",
            "sh",
            jar.toString(),
            logsDir.toString(),
        )

    /** JW-01: shown when the daemon never answers after a cold start. Reads only the filesystem. */
    internal fun printBootLogTail() = spawn.printBootLogTail()

    /** Cold-start the daemon detached (survives this CLI exiting) and wait until it answers with
     *  [expectedVersion] (this CLI's own, or the one an upgrade just activated). */
    internal fun ensureDaemon(port: Int, expectedVersion: String = GATEWAY_VERSION): Boolean {
        if (health.daemonUp(port, expectedVersion)) return true
        // custom-provider (cp-ready): one miss on a BOUND port is not "nothing is listening" — it may be a daemon
        // up but slow to answer its first /health. Wait it out on the same budget a daemon this CLI starts itself
        // gets, rather than concluding "still shutting down" or spawning a second one beside it.
        val bound = if (health.controlPortBound(port)) {
            health.waitForBoundDaemon(port, expectedVersion, startupPolls, POLL_INTERVAL_MS)
        } else {
            BoundDaemon.Free
        }
        return when (bound) {
            BoundDaemon.Up -> true
            BoundDaemon.Starting -> {
                output.line(
                    "splice: control port $port is still bound (a daemon is still shutting down); " +
                        "retry in a moment",
                )
                false
            }
            // OtherVersion keeps today's handling: never waited on further, just the normal start/spawn below.
            BoundDaemon.OtherVersion, BoundDaemon.Free -> when (val route = supervised.route()) {
                is ColdStartRoute.Unit -> startUnit(route, port, expectedVersion)
                is ColdStartRoute.Raw -> spawnHere(route.reason, port, expectedVersion)
            }
        }
    }

    /** V4-190: the supervisor unit exists and this shell is on its defaults, so the unit is the only
     *  thing that may start a daemon here. A unit that never answers is reported with its journal;
     *  a second daemon is never spawned beside it (that is how every squatter of 2026-09-21 was born). */
    private fun startUnit(route: ColdStartRoute.Unit, port: Int, expectedVersion: String): Boolean {
        val unit = route.unit
        // V4-409: the unit is only this shell's to start when it runs this home's daemon; `splice dashboard`
        // from a scratch home used to start the everyday daemon here and then wait on its own port.
        refusalFor(route, port, "starting")?.let { refusal ->
            output.line(refusal)
            return false
        }
        output.line("splice: starting $unit…")
        val up = supervised.start(unit) && waitUntilUp(port, expectedVersion)
        if (!up) {
            val budget = Duration.ofMillis(startupPolls * POLL_INTERVAL_MS).toSeconds()
            output.line(
                "splice: $unit did not answer /health with $expectedVersion within ${budget}s; never starting " +
                    "a second daemon beside it. See: systemctl --user status $unit; journalctl --user -u $unit -n 50",
            )
        }
        return up
    }

    /** The unit this shell's cold start routes to, whether or not it is running: a unit that is down
     *  or restarting is still the one a start goes through (Oct 1: a crash-looping unit lost its port to
     *  a `splice start` that ran the daemon in a terminal). */
    internal fun supervisorUnit(): String? = (supervised.route() as? ColdStartRoute.Unit)?.unit

    /** V4-243: the unit whose running daemon a restart replaces, when the route is the unit's. */
    internal fun activeUnit(unit: String? = supervisorUnit()): String? = unit?.takeIf { supervised.active(it) }

    /** Resolve the route once: a second lookup must not authorize a unit we never checked. */
    internal fun restartRoute(port: Int): RestartRoute {
        val route = supervised.route() as? ColdStartRoute.Unit ?: return RestartRoute.Standalone
        val refusal = refusalFor(route, port, "restarting")
        return when {
            refusal != null -> RestartRoute.Refused(refusal)
            activeUnit(route.unit) != null -> RestartRoute.Managed(route.unit)
            else -> RestartRoute.Standalone
        }
    }

    /** V4-409: one composer for the sentence, so a start and a restart refuse in the same words, each naming
     *  what it was about to do ([doing]). The clause after the reason is true of both. */
    private fun refusalFor(route: ColdStartRoute.Unit, port: Int, doing: String): String? {
        val foreign = route.ownership(port) as? UnitOwnership.Foreign ?: return null
        return "splice: not $doing ${route.unit}: ${foreign.reason}. Nothing was stopped, started or restarted. " +
            "To run this home's own daemon apart from the unit, set SPLICE_CONFIG to its splice.toml."
    }

    /** V4-243: systemd restarts [unit] (stop with SIGTERM, which drains, then start at once, the
     *  restart counter reset), and the daemon must then answer with [expectedVersion]. Stopping the
     *  daemon here and starting the unit after is the path that waited out the unit's backoff: the
     *  start reached a unit still active in its shutdown tail, a no-op, and the exit then waited
     *  46 s at the sixth automatic restart (2026-09-25). */
    internal fun restartUnit(unit: String, port: Int, expectedVersion: String): Boolean {
        // #523: the next daemon starts beside the running one only under a launcher of this build. One from an
        // earlier build keeps running whatever it was written to run, so the unit is restarted whole and the
        // installed launcher takes its place.
        val serving = health.healthView(port)?.process
        if (serving?.launcher == SHIM_VERSION && rolled(unit, port, expectedVersion, serving.pid)) return true
        output.line(
            "splice: restarting $unit; a running turn ends with the restart line, and new requests wait for " +
                "the next daemon…",
        )
        val up = supervised.restart(unit) && waitUntilUp(port, expectedVersion)
        if (!up) {
            val budget = Duration.ofMillis(startupPolls * POLL_INTERVAL_MS).toSeconds()
            output.line(
                "splice: $unit did not come back answering /health with $expectedVersion within ${budget}s. " +
                    "See: systemctl --user status $unit; journalctl --user -u $unit -n 50",
            )
        }
        return up
    }

    /** The raw spawn: a box with no unit, or a shell a selector points at a daemon of its own. */
    private fun spawnHere(reason: String, port: Int, expectedVersion: String): Boolean {
        val jar = spawn.startableJar(port) ?: return false
        output.line("splice: starting the daemon here ($reason)…")
        val up = spawn.spawnDaemon(daemonLaunchArgv(jar, spawn.logsDir())) && waitUntilUp(port, expectedVersion)
        // JW-01: when the daemon never answers, the reason is in the boot log — print it here
        // instead of leaving "starting the daemon…" as the last line the operator ever sees.
        if (!up) spawn.printBootLogTail()
        return up
    }

    /** Poll until the daemon answers on [port] with [expectedVersion], or the startup budget runs out. */
    private fun waitUntilUp(port: Int, expectedVersion: String): Boolean {
        repeat(startupPolls) {
            if (health.daemonUp(port, expectedVersion)) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return health.daemonUp(port, expectedVersion)
    }

    /** #523: the restart that cuts no answer in the middle. The daemon on [port] runs under the launcher's
     *  supervisor, so [unit] is signalled to start the next daemon beside it; the running one hands over and
     *  finishes what it is answering. Done when another process than [from] answers /health with
     *  [expectedVersion]. False, having said so, when the next daemon did not take over: the caller then restarts
     *  the unit the way it always has. */
    private fun rolled(unit: String, port: Int, expectedVersion: String, from: Long?): Boolean {
        output.line(
            "splice: starting the next daemon beside the running one; the change applies as soon as it answers. " +
                "An answer or compaction already arriving finishes on the running one, except on a Muse command " +
                "or a local runtime that pins conversations to slots. A turn not yet answering ends with the " +
                "restart line and Claude Code sends it again; new requests go to the next daemon…",
        )
        val up = supervised.roll(unit) && waitUntilNext(port, expectedVersion, from)
        if (!up) output.line("splice: the next daemon did not take over; restarting $unit instead")
        return up
    }

    private fun waitUntilNext(port: Int, expectedVersion: String, from: Long?): Boolean {
        repeat(startupPolls) {
            if (nextAnswers(port, expectedVersion, from)) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return nextAnswers(port, expectedVersion, from)
    }

    private fun nextAnswers(port: Int, expectedVersion: String, from: Long?): Boolean {
        val view = health.healthView(port) ?: return false
        return view.version == expectedVersion && view.process.pid != null && view.process.pid != from
    }
}

// V4-74: 62s = the old daemon's halt floor (57s) plus a 5s margin, because a restart now waits for
// the outgoing daemon to DRAIN ITS IN-FLIGHT TURNS (up to 45s) before it releases the lock. This
// budget must stay above DaemonLockWait's LOCK_WAIT_POLLS for the same reason that derived it from
// the floor: a spawner that gave up first would report a failure for a restart that was working.
internal const val STARTUP_POLLS = 248
private const val POLL_INTERVAL_MS = 250L

/** V4-258: the daemon argument both cold-start launchers pass (this argv and splice-launch) to say the
 *  daemon's stderr is daemon-boot.log, so the daemon keeps daemon.log's lines out of it. */
public const val BOOT_LOG_FLAG: String = "--stderr-is-boot-log"
