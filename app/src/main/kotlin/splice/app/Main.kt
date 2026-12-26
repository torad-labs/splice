// NEW: process entry (P4-SUP). `main` is suspend, so no runBlocking exists anywhere. Acquires the
// single-flight daemon lock, loads topology, starts the daemon, installs a
// shutdown hook. `splice daemon` runs it; a bare `splice` does too when no terminal is attached, and prints the start
// screen when one is. Other subcommands route to the CLI (P5-CLI).
package splice.app

import kotlinx.coroutines.CompletableDeferred
import splice.app.control.HandOver
import splice.app.control.NextDaemon
import splice.app.daemon.BootRead
import splice.app.daemon.BootWarnings
import splice.app.daemon.ContainerWorker
import splice.app.daemon.DaemonJvmLogs
import splice.app.daemon.DaemonLock
import splice.app.daemon.DaemonLockWait
import splice.app.daemon.HeapFlags
import splice.app.daemon.Launcher
import splice.app.daemon.LockOutcome
import splice.app.daemon.SOCKET_WORKER_COMMAND
import splice.app.daemon.Succession
import splice.client.wrap.WrapGuard
import splice.client.wrap.WrapProfile
import splice.core.terminal.TerminalOutput
import splice.core.util.DaemonLog
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.ProcessEnv
import splice.core.util.TopologyRefusal
import splice.launch.install.InstallShim
import splice.lifecycle.manager.ManagerHome
import splice.lifecycle.restart.ShutdownDaemon
import splice.lifecycle.start.BOOT_LOG_FLAG
import splice.sessions.peerhost.PEER_HOST_COMMAND
import splice.sessions.peerhost.PeerHostRun
import splice.storage.config.InstallPaths
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.security.Security
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

public suspend fun main(args: Array<String>) {
    // Kill JVM negative-DNS caching BEFORE any lookup (kimi 07:00 burst, 2026-07-18): the JVM
    // caches a FAILED lookup for 10s by default, so one resolver timeout for api.kimi.com poisoned
    // every following request — 37 turn failures from one blip, including 5ms "failures" that never
    // touched the network. A long-lived proxy must re-ask on each miss; successful-lookup caching
    // (30s) stays as is. Retry backoff (200-800ms) only works against real lookups, not a poison
    // window three times its whole budget. Pin it explicitly too — the positive TTL's vendor
    // default is unspecified/-1 without a SecurityManager, so leaving it implicit is the same
    // latent-default trap G10 (stale shim) already burned once.
    Security.setProperty("networkaddress.cache.negative.ttl", "0")
    Security.setProperty("networkaddress.cache.ttl", "30")
    // V4-74: THE DAEMON'S ORDERED STOP IS THE ONLY SHUTDOWN OWNER. Ktor's EmbeddedServer registers
    // its OWN JVM shutdown hook per engine, and on SIGTERM those hooks run CONCURRENTLY with the
    // hook below (shutdown -> daemon.stop -> stopHeads -> HeadServer.stopLocked): engine.stop
    // disposes the application scope and cancels every call handler, so the in-flight SSE write
    // fails and the turn ends as a conn-reset AFTER content — which Claude Code does not retry, it
    // prints "API Error: Connection lost mid-response". MEASURED on the operator's session: two
    // restarts, both cutting a mid-stream turn in the same second, with no stop: draining line ever.
    //
    // The switch, read from the ktor-server-core-jvm 3.5.2 bytecode rather than guessed:
    // ShutdownHookJvmKt's static initializer computes SHUTDOWN_HOOK_ENABLED as
    // System.getProperty("io.ktor.server.engine.ShutdownHook", "true") == "true", and
    // ShutdownHookKt.addShutdownHook (called by EmbeddedServer.start) reads that flag and returns
    // WITHOUT registering the hook when it is false. Two properties of that read matter here: it is
    // an EQUALITY test against the literal "true", so "false" disables it; and the value is cached
    // in a static final, so it must be set BEFORE the class is first loaded — which is here, before
    // any engine exists. One property covers every embeddedServer in the process, head engines AND
    // ControlServer's, which is why this is a process-wide line and not a per-engine flag.
    when (args.firstOrNull()) {
        // `splice` typed alone on a terminal is a person asking what it does, and the CLI answers with its start
        // screen. With no terminal the bare run stays the daemon's, for a unit or script that never spelled `daemon`.
        null -> BareSplice().run(args)
        "daemon" -> DaemonProcess(args.toList()).runDaemon()
        SOCKET_WORKER_COMMAND -> DaemonProcess(container = ContainerWorker(EnvReader(System::getenv))).runDaemon()
        PEER_HOST_COMMAND -> exitProcess(PeerHostRun(args.drop(1)).run())
        "start" -> BareSplice().start(args)
        else -> exitProcess(splice.app.cli.Cli().runCli(args))
    }
}

private class BareSplice {
    suspend fun start(args: Array<String>) {
        LifecycleWiring.startThroughUnit()?.let(::exitProcess) ?: DaemonProcess(args.toList()).runDaemon()
    }

    suspend fun run(args: Array<String>) {
        if (System.console() == null) DaemonProcess().runDaemon() else exitProcess(splice.app.cli.Cli().runCli(args))
    }
}

/** The daemon process's own scaffolding — boot, bounded teardown, and the two log sinks that must
 *  exist before anything that can throw. A constructed collaborator rather than a set of free
 *  functions (Kotlin style law, 2026-08-15); `fun main` above stays top-level because the JVM
 *  entry point must be static, which the law exempts. */
internal class DaemonProcess(
    private val args: List<String> = emptyList(),
    private val boundary: DaemonBoundary = DaemonBoundary(),
    private val container: ContainerWorker? = null,
) {

    internal suspend fun runDaemon() {
        armShutdownOwnership()
        // The BOOTSTRAP state paths: the crash log needs a path before anything can throw, and
        // [daemon].state_dir cannot be known until the topology below has parsed — so the net is
        // armed against the default and the override is applied immediately after the parse.
        // JW-01: the boot-failure net exists BEFORE anything that can throw (lock, TOML parse,
        // daemon.start). Both cold-start paths used to launch the JVM with output discarded, so a
        // pre-logger stack trace died in /dev/null and the operator saw only "failed version
        // handshake (got <none>)".
        if (container == null) {
            Thread.setDefaultUncaughtExceptionHandler(bootFailureHandler(StatePaths()) { exitProcess(it) })
        }
        val start = prepare()
        val lock = DaemonLock(start.statePaths.daemonLockFile)
        val controlPort = TopologyStatePaths(start.statePaths.envReader)
            .controlPort(start.loaded.topology, start.statePaths)
        // FAIL-CLOSED: a socket manager's hand-off is read and checked BEFORE anything binds, and before the running
        // daemon is asked to hand over, so a start that refuses its sockets leaves that daemon serving.
        val handoff = container?.preflight(start, controlPort) ?: handedOver(start, controlPort)
        val lockWait = DaemonLockWait()
        val lost = LostLock(controlPort, lockWait.windowMs())
        val err = TerminalOutput(System.err::println)
        // #523: a daemon the launcher started beside a running one asks it to hand over, then waits for the lock.
        val succession = Succession(EnvReader(System::getenv), lockWait, err, container)
        // #525: what this start can make without the lock is begun before the wait for it, not after.
        if (container == null) boundary.beginAheadOfLock(start.statePaths.stateDir)
        if (lockLost(start, succession.acquire(lock, controlPort), lost, err)) return
        lock.use {
            if (container != null) {
                container.requireTransfer()
                boundary.beginAheadOfLock(start.statePaths.stateDir)
            }
            serveOwned(start, handoff, lock, controlPort)
        }
    }

    /** What the socket manager handed this start. One that cannot be trusted ends it with every reason at once, in
     *  daemon.log and on stderr, the way a config finding does. */
    private fun handedOver(start: StartState, controlPort: Int): Handoff.Accepted {
        val handoff = SocketHandoff(EnvReader(System::getenv)).resolve(start.loaded.topology, controlPort)
        return when (handoff) {
            is Handoff.Accepted -> handoff
            is Handoff.Refused -> {
                val log = persistentLogger(start.statePaths.logsDir)
                log("[daemon] socket activation refused; nothing was bound:\n${handoff.listed()}\n")
                AsyncFileIo.drain()
                exitProcess(DAEMON_REFUSED_EXIT)
            }
        }
    }

    private suspend fun serveOwned(start: StartState, handoff: Handoff.Accepted, lock: DaemonLock, controlPort: Int) {
        val topology = start.loaded.topology
        val statePaths = start.statePaths
        if (container != null) Thread.setDefaultUncaughtExceptionHandler(bootFailureHandler(statePaths))
        val log = persistentLogger(statePaths.logsDir)
        // Components that would otherwise fall back to bare stderr (auth providers, ConfigService,
        // ResponsesProvider) default to this sink, so their diagnostics reach daemon.log and therefore
        // /mgmt/logs. Injection still wins where a caller passes its own (wall kt-no-println).
        DaemonLog.install(log)
        // The launcher's heap flags, set here too, so a daemon started without splice-launch returns its heap the same way.
        HeapFlags(log).apply()
        // Where the heap dump and the GC log go is the state this daemon resolved, not something the launcher guessed.
        DaemonJvmLogs(log).apply(statePaths)
        // #525: the moves in flight are cleared once this process holds the lock. Until Nov 12, 2026 the sweep ran
        // before it, so a start that waits for a running daemon to hand over, or loses to one, deleted the records
        // of moves that daemon was still carrying out.
        val permissions = if (container != null) activateFiles(start) else start.ownerOnlyLines
        (permissions + boundary.clearMovesInFlight(statePaths)).forEach { log(it) }
        BootWarnings(log).say(start.loaded, statePaths)
        start.boot.modes.log(log)
        // Oct 15: the splice manager's folder, refreshed from this release, because auto-update never reruns init. Best
        // effort: a failure is logged and never refuses boot.
        ManagerHome(start.topologyPath, statePaths.stateDir, log).ensureBestEffort()
        val shutdownSignal = CompletableDeferred<Unit>()
        val retireSignal = CompletableDeferred<Unit>()
        InstallShim().shimStalenessWarning(EnvReader(System::getenv))?.let { log("$it\n") }
        val serving = handoff.serving(log)
        val daemon = Daemon(
            topology,
            statePaths,
            log = log,
            shutdownDaemon = { shutdownSignal.complete(Unit) },
            // JW-04: the booted config identity, published on /health so an edited-but-inert
            // splice.toml is visible to the shim, doctor, and the dashboard.
            topologyDigest = start.loaded.digest,
            topologyPath = start.topologyPath,
            startup = DaemonStartup(
                serving,
                handOver(retireSignal),
                start.boot.modes,
                declared = start.loaded.declared,
            ),
        )

        // V4-445: keeps a wrapped plain `claude` wrapped across Claude Code's own updates. Production only: it
        // watches the real ~/.local/bin, which a test daemon must never do.
        val install = InstallPaths(envReader = statePaths.envReader)
        WrapGuard(WrapProfile.head(statePaths, install), install.binDir, log).use { guard ->
            guard.start()
            if (container != null) containerStart = ContainerStart(statePaths, controlPort)
            DaemonRun(this, boundary, container = container).serve(daemon, lock, shutdownSignal, retireSignal)
        }
    }

    private fun activateFiles(start: StartState): List<String> {
        val permissions = secureStateDirs(start.statePaths) + secureConfig(start.topologyPath)
        return permissions + start.boot.modes.persist()
    }

    /** V4-74: THE DAEMON'S ORDERED STOP IS THE ONLY SHUTDOWN OWNER, and this is where that is armed.
     *
     *  Ktor's EmbeddedServer registers its OWN JVM shutdown hook per engine, and on SIGTERM those
     *  hooks run CONCURRENTLY with the hook registered below (shutdown -> daemon.stop -> stopHeads ->
     *  HeadServer.stopLocked): engine.stop disposes the application scope and cancels every call
     *  handler, so an in-flight SSE write fails and the turn ends as a conn-reset AFTER content —
     *  which Claude Code does not retry, it prints "API Error: Connection lost mid-response".
     *  MEASURED on the operator's own session: two restarts, each cutting a mid-stream turn in the
     *  same second, with no stop: draining line ever reaching the log.
     *
     *  The switch, read from the ktor-server-core-jvm 3.5.2 bytecode rather than guessed:
     *  ShutdownHookJvmKt's static initializer computes SHUTDOWN_HOOK_ENABLED as
     *  System.getProperty("io.ktor.server.engine.ShutdownHook", "true") == "true", and
     *  ShutdownHookKt.addShutdownHook — called by EmbeddedServer.start — reads that flag and returns
     *  WITHOUT registering the hook when it is false. Two properties of that read decide where this
     *  call has to live: it is an EQUALITY test against the literal "true", so "false" disables it;
     *  and the value is cached in a static final, so it must be set BEFORE the class is first
     *  loaded, which is why this runs at the top of runDaemon — ahead of the lock, the topology read
     *  and every engine. ONE property covers every embeddedServer in the process, the head engines
     *  AND ControlServer's, which is why it is a process-wide line and not a per-engine flag.
     *
     *  Callable on its own so the boot seam is testable: see DaemonStopBudgetTest. */
    internal fun armShutdownOwnership() {
        System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
    }

    // Run [teardown] under a hard deadline: a daemon watchdog thread [halt]s the JVM if teardown overruns
    // [deadlineMs]. A cancel (withTimeoutOrNull) can't kill a thread stuck in uninterruptible blocking work
    // (a wedged engine stop), so halt is the floor that guarantees termination, and it ends with STOP_OVERRAN_EXIT_CODE so a stop that was cut off never reports a clean exit. On a clean finish the
    // watchdog is disarmed via [halted] so halt never fires. [halt] is injected so tests exercise both paths.
    internal suspend fun runBoundedTeardown(deadlineMs: Long, halt: HaltJvm, teardown: Teardown) {
        val halted = AtomicBoolean(false)
        // A named single-thread scheduler holding ONE delayed task, not a raw thread parked in
        // Thread.sleep: same daemon-ness (the JVM never waits on it), same one-shot firing at
        // [deadlineMs], and the disarm is now structural — shutdownNow() drops the pending task
        // instead of leaving a thread asleep until the deadline to discover the CAS already lost.
        // The CAS stays as the race floor for the case where the task is already running.
        val watchdog = Executors.newSingleThreadScheduledExecutor { task ->
            Executors.defaultThreadFactory().newThread(task).apply {
                name = "splice-teardown-watchdog"
                isDaemon = true
            }
        }
        watchdog.schedule(
            Runnable {
                if (halted.compareAndSet(false, true)) {
                    System.err.println("[daemon] stop exceeded ${deadlineMs}ms; halting")
                    halt(STOP_OVERRAN_EXIT_CODE)
                }
            },
            deadlineMs,
            TimeUnit.MILLISECONDS,
        )
        try {
            teardown()
        } finally {
            halted.set(true)
            watchdog.shutdownNow()
        }
    }

    /** V4-258: a launcher that sends this daemon's stderr into daemon-boot.log passes [BOOT_LOG_FLAG],
     *  and daemon.log's lines then stay out of it once the daemon is up. V4-353: until then they reach it
     *  too, because the boot log is what a cold start prints when the daemon never answers. */
    internal fun persistentLogger(logsDir: Path, maxBytes: Long = MAX_LOG_BYTES): LogSink {
        val stderrIsBootLog = BOOT_LOG_FLAG in args
        return boundary.persistentLogger(logsDir, maxBytes, echoToStderr = StderrEcho { !stderrIsBootLog || booting })
    }

    /** V4-353: the daemon is up (its control plane bound); the boot log's copy of daemon.log ends here. */
    private data class ContainerStart(val paths: StatePaths, val controlPort: Int)

    private var containerStart: ContainerStart? = null

    internal fun bootEnded() {
        containerStart?.let { container?.ready(it.paths, it.controlPort) }
        booting = false
    }

    @Volatile
    private var booting = true

    /** Reports an uncaught failure. One that says splice.toml cannot serve, or that [config] is there and cannot be
     *  read, ends the start through [refused], so the launcher can tell a file to fix from a release that crashes. */
    internal fun bootFailureHandler(
        statePaths: StatePaths,
        config: Path = TopologyLoader.configPath(),
        refused: HaltJvm = HaltJvm {},
    ): Thread.UncaughtExceptionHandler {
        val report = boundary.bootFailureHandler(statePaths)
        return Thread.UncaughtExceptionHandler { thread, failure ->
            report.uncaughtException(thread, failure)
            val unread = failure is FileSystemException && failure.file == config.toString()
            val refusal = failure is TopologyRefusal || unread
            if (refusal && booting) refused(DAEMON_REFUSED_EXIT)
        }
    }

    /** Whether the start lost the lock to another process; when it did, why it exits goes to [err], then
     *  what [start] made owner-only before the lock. V4-284: those lines waited for the logger, which
     *  only a winner makes, so a loser that changed a file's mode never said so. */
    internal fun lockLost(start: StartState, outcome: LockOutcome, lost: LostLock, err: TerminalOutput): Boolean {
        val why = when (outcome) {
            LockOutcome.WON -> return false
            LockOutcome.PEER_SERVING ->
                "[daemon] another splice daemon serves on :${lost.controlPort}; exiting (the winner serves)"
            LockOutcome.EXPIRED ->
                "[daemon] the daemon lock stayed held for ${lost.windowMs}ms by a process that is not " +
                    "serving on :${lost.controlPort}; exiting. Find that process (`splice doctor`) and retry"
        }
        err.line(why)
        start.ownerOnlyLines.forEach(err::line)
        return true
    }

    /** The start up to its lock (V4-280: split out of [runDaemon] so a test drives the steps the start
     *  itself runs; a start that dropped a secure call used to pass every test). [env] is the process's
     *  environment, a test's own map under test. */
    internal fun prepare(env: EnvReader = ProcessEnv): StartState {
        // The topology is read BEFORE the lock so a loser can health-check the winner's control
        // port (DaemonLockWait): reading is what the winner does next anyway, and a materialized
        // example is idempotent between the two.
        val topologyPath = TopologyLoader.configPath(env)
        if (container != null) require(Files.isRegularFile(topologyPath)) { "container worker requires splice.toml" }
        // v0.4.0 section 10: what a local runtime that is up refuses is a warning beside the file's own.
        // Failure-handling slice 4: so is a retired knob splice's environment or its saved settings still set.
        // The modes the jar carries are read once, here: a broken one is off, a `[modes.<name>]` table naming none is
        // left out (modes/README.md), and the daemon keeps this one reading for its life.
        val boot = BootRead(env)
        val loaded = TopologyLoader.loadForBoot(topologyPath, boot.runtimes(), boot.beside())
        // V4-109: [daemon].state_dir is HONOURED from here on. It could not be applied before this
        // point: the boot-failure net is armed at the top with a StatePaths because it must exist
        // before anything that can throw (JW-01), and the state dir is what the lock, config.json
        // and the per-head stat files are rooted at — so the override is resolved the moment the
        // topology has parsed and then used by EVERY later step. The one visible consequence of
        // that ordering is stated rather than left to be discovered: an overriding daemon moves its
        // state but not the crash log, which the net already captured against the default.
        // The same resolver every CLI reader of this state uses (TopologyStatePaths), so `splice
        // restart`, doctor and logs look where this daemon writes.
        val statePaths = TopologyStatePaths(env).of(loaded.topology)
        // v0.4.0: the state splice owns is owner-only BEFORE the first write into it (the lock), and
        // (V4-278) so are splice.toml and its backups, which can hold header secrets and which an older
        // splice left at the umask. What they say is logged once the logger exists.
        val start = StartState(topologyPath, loaded, statePaths, emptyList(), boot)
        return if (container == null) start.copy(ownerOnlyLines = activateFiles(start)) else start
    }

    /** #523: only under the launcher's supervisor is there a next daemon to hand over to. */
    private fun handOver(retire: CompletableDeferred<Unit>): HandOver? = Launcher(container = container)
        .takeIf { it.supervises }
        ?.let { launcher -> HandOver(ShutdownDaemon { retire.complete(Unit) }, NextDaemon(launcher::startNext)) }

    internal fun secureStateDirs(statePaths: StatePaths): List<String> = boundary.secureStateDirs(statePaths)

    internal fun secureConfig(configPath: Path): List<String> = boundary.secureConfig(configPath)
}

/** What a start that lost the lock says about the winner: the port it serves on, and how long the
 *  lock was waited for. */
internal data class LostLock(val controlPort: Int, val windowMs: Long)

/** What the start knows when it takes the lock: the topology it read and where, where its state
 *  lives, and the owner-only step's lines, logged once the logger exists. */
internal data class StartState(
    val topologyPath: Path,
    val loaded: TopologyLoader.LoadedTopology,
    val statePaths: StatePaths,
    val ownerOnlyLines: List<String>,
    val boot: BootRead,
)

// The cooperative cap. Its floor — this + TEARDOWN_TAIL_GRACE_MS = 57s — must stay BELOW the CLI's
// graceful stop rung (GRACEFUL_POLLS in features/lifecycle's DaemonStop.kt, 60s), so a bounded stop
// is never mistaken for a hung one and SIGTERM cannot land mid-tail. The two constants are a pair:
// change one, check the other. (The comment here previously cited a 15s CLI budget that the
// escalation ladder replaced, while the real rung had shrunk to exactly 8s — equal to this cap, zero margin.)
// Also above the head-stop phase's HEAD_STOP_BUDGET_MS so the graceful path wins the common case.
//
// V4-74 — THE WHOLE LADDER, innermost first, because raising one link alone is DEAD CODE:
//   drain 45s (HeadServer) < head budget 50s (HeadShutdown) < this cap 55s
//   < halt floor 57s (this + TEARDOWN_TAIL_GRACE_MS) < CLI rung 60s (DaemonStop)
//   < systemd TimeoutStopSec (the external bound: 75s in the host unit, 90s by systemd's default).
// The reason the drain had to grow is a measured turn length: a restart used to cancel every
// in-flight turn at 8s, and a deepseek turn runs 7 to 16s. DaemonStopBudgetTest pins the ordering
// so the next person who raises one link gets a red instead of a silently ineffective constant.
internal const val STOP_DEADLINE_MS = 55_000L
internal const val TEARDOWN_TAIL_GRACE_MS = 2_000L

// The halt floor waits this long for request-log lines already on the file lane before it ends the process: 57s + 1s stays under the CLI rung.
internal const val HALT_DRAIN_MS = 1_000L

// The exit status of a stop the halt watchdog cut off. Not 0 (a clean exit) and not 143 (the unit's SuccessExitStatus),
// so systemd and anything else reading the status can tell a forced halt from a stop that finished.
internal const val STOP_OVERRAN_EXIT_CODE = 70

// The exit status of a start that refused its splice.toml or the sockets it was handed (EX_CONFIG in sysexits.h). The
// launcher reads it (SD_REFUSED in splice-launch): the release is not at fault, so it counts as no crash of it.
internal const val DAEMON_REFUSED_EXIT = 78
