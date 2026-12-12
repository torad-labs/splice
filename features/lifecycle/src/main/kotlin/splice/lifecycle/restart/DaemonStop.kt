// NEW: the POSIX process-lifecycle half of stopping a daemon — the escalation ladder (cooperative
// shutdown, SIGTERM, SIGKILL), the port-release poll, and the `ss`-scoped process lookup that keeps
// every signal aimed at the process holding the TARGET control port. Split from ControlPlaneClient,
// which is HTTP transport and nothing else: this file shells out to `ss`, matches process cmdlines,
// signals through ProcessHandle and polls TCP ports — none of which is HTTP. Symmetric with
// DaemonLaunch, which exists on the cold-start side for exactly the same reason. In features/lifecycle
// since LAYOUT-01: its lines go through TerminalOutput, and the port->process lookup it signals
// through (DaemonSignals.kt) came with it from app's DaemonBoundary.
package splice.lifecycle.restart

import splice.core.terminal.TerminalOutput
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.DaemonHealth
import splice.daemonclient.DaemonProbe
import splice.daemonclient.Reading
import java.util.concurrent.TimeUnit

/** A restart may only stop a standalone process. Its PID, when known, binds the POST to that generation. */
public const val STANDALONE_STOP_PARAM: String = "standalone"

/** Stopping the daemon: ask over the control plane, then escalate through OS signals until every
 *  port it owned is free. Constructed by the `restart` verb (Kotlin style law, 2026-08-15: main
 *  sources carry no top-level functions); every member keeps the old function's name. */
internal class DaemonStop(private val output: TerminalOutput, errors: TerminalOutput) {

    private val owner = DaemonPortOwner(errors)
    private val health = DaemonHealth()

    fun running(port: Int): StopTarget? = owner.running(port)

    /** An isolated shell can still reach a managed port. Neither its launcher nor a later occupant is
     *  this standalone stop's to act on, even if it accepts the same management key. */
    fun refused(target: StopTarget, serving: DaemonProbe.HealthProcess? = target.process): Boolean {
        val reason = when {
            target.sharedListener -> "multiple processes share this listener; restart it through its service"
            target.pid != null && serving?.pid != null && target.pid != serving.pid ->
                "pid ${serving.pid} replaced pid ${target.pid}"
            !serving?.launcher.isNullOrBlank() -> "a launcher supervises this daemon; restart it through its service"
            else -> return false
        }
        output.line("splice: not stopping the daemon on :${target.port}: $reason")
        return true
    }

    /** A graceful teardown can drop the connection mid-response. Observe the port, not the POST result. */
    private fun requestShutdown(target: StopTarget, key: String): Boolean {
        val port = target.port
        val url = "http://127.0.0.1:$port/api/daemon/shutdown?$STANDALONE_STOP_PARAM=${target.pid ?: ""}"
        // F1: SEE the shutdown status — a 401/403 names the root cause (mgmt-key mismatch), which
        // the old fire-and-forget silently swallowed, then escalated as if the daemon were merely
        // slow (observed twice on 2026-08-11). statusOf does not gate on 2xx the way request() does.
        when (val status = ControlPlaneClient.statusOf(url, "POST", key)) {
            HttpStatus.CONFLICT -> {
                output.line("splice: not stopping the daemon on :$port: it is no longer the standalone target")
                return false
            }
            HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN -> output.line(
                "splice: shutdown request REJECTED: the mgmt key on disk does not match the " +
                    "running daemon's. Escalating to OS signals (scoped to the daemon on :$port).",
            )
            null -> Unit // transport drop on graceful teardown is expected; the poll decides
            in HTTP_OK..HTTP_LAST_SUCCESS -> Unit // 202 Accepted: the daemon is stopping cooperatively
            // Everything else — 404 from a daemon predating the endpoint, 500, 503 — used to fall
            // into the same `else` as 202 and be read as a cooperative stop, so the CLI sat out the
            // whole graceful rung waiting on a request the daemon never honoured.
            else -> output.line("splice: shutdown returned HTTP $status, which is not an accepted stop; escalating.")
        }
        return true
    }

    /** Recheck the original identity after the compaction wait, then observe it through every rung.
     *  Both graceful and SIGTERM rungs wait out the configured server drain and close margin (#885). */
    fun stopDaemon(
        target: StopTarget,
        key: String,
        headPorts: List<Int>,
        drainSeconds: Int,
        turnsInFlight: Int?,
    ): Boolean {
        if (refused(target, health.healthView(target.port)?.process) || !requestShutdown(target, key)) return false
        val extraPolls = if (drainSeconds > 0) {
            (TimeUnit.SECONDS.toMillis(drainSeconds.toLong() + SERVER_CLOSE_MARGIN_S) / POLL_INTERVAL_MS).toInt()
        } else {
            0
        }
        val gracefulPolls = GRACEFUL_POLLS + extraPolls
        val sigtermPolls = SIGTERM_POLLS + extraPolls
        // The wait is said only when a turn may be holding the daemon: [turnsInFlight] is zero when the daemon said it
        // carries none, and until Nov 30, 2026 that stop was announced as a 60-second wait it never had.
        if (turnsInFlight != 0) {
            output.line(
                "splice: waiting up to ${TimeUnit.MILLISECONDS.toSeconds(gracefulPolls * POLL_INTERVAL_MS)}s " +
                    "for in-flight turns to finish before the daemon stops (a held turn is the feature, not a hang).",
            )
        }
        var state = pollStopped(target, headPorts, gracefulPolls)
        if (state == StopState.BOUND) {
            escalate(target, "SIGTERM", "ignored the shutdown request") { it.destroy() }
            state = pollStopped(target, headPorts, sigtermPolls)
        }
        if (state == StopState.BOUND) {
            escalate(target, "SIGKILL", "survived SIGTERM past the halt floor") { it.destroyForcibly() }
            state = pollStopped(target, headPorts, SIGKILL_POLLS)
        }
        if (state == StopState.BOUND) output.line("splice: the daemon's ports did not become free; restart aborted")
        return state == StopState.FREE
    }

    /** Send one rung's signal, and SAY SO when it could not be sent.
     *
     *  Both rungs used `daemonOnPort(port)?.let { … }`, so every not-found case — `ss` missing from
     *  PATH (pidsOnPort's IOException becomes an empty list), an unreadable commandLine, or a daemon
     *  launched in a shape the cmdline predicate does not match (`./gradlew run`, a wrapper, a
     *  versioned jar) — skipped the signal in total silence. The "escalation ladder" then degraded
     *  to plain polling and the operator was told only "the daemon did not stop", with no hint that
     *  nothing was ever signalled. destroy()/destroyForcibly() also RETURN whether the signal was
     *  delivered, and both returns were discarded while the preceding println already claimed it
     *  had been sent. */
    private fun escalate(target: StopTarget, signal: String, why: String, send: SignalSend) {
        val port = target.port
        val handle = owner.stillOnPort(target)
        if (handle == null) {
            output.line(
                "splice: cannot confirm the original daemon still holds :$port; cannot send $signal " +
                    "(is `ss` on PATH? was the daemon started from a non-standard jar?)",
            )
            return
        }
        output.line("splice: daemon pid ${handle.pid()} on :$port $why; sending $signal")
        if (!send(handle)) {
            output.line("splice: $signal to pid ${handle.pid()} was REFUSED (not permitted / already gone)")
        }
    }

    private enum class StopState { BOUND, FREE, REFUSED }

    private fun pollStopped(target: StopTarget, headPorts: List<Int>, polls: Int): StopState {
        repeat(polls) {
            val state = stopState(target, headPorts)
            if (state != StopState.BOUND) return state
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return stopState(target, headPorts)
    }

    /** "Stopped" means EVERY port this daemon owned is free — the control port AND the head ports.
     *  Checking only the control port (F3) let the ladder report success while :3099 lingered on
     *  non-daemon Netty threads; the next restart then boots a head into EADDRINUSE and it lands
     *  permanently failed. A daemon whose control server quit answering can still hold its ports. */
    private fun stopState(target: StopTarget, headPorts: List<Int>): StopState {
        val view = health.healthView(target.port)
        return when {
            refused(target, view?.process) -> StopState.REFUSED
            view?.version != null || health.controlPortBound(target.port) -> StopState.BOUND
            headPorts.any { health.controlPortBound(it) } -> StopState.BOUND
            else -> StopState.FREE
        }
    }
}

/** Which ports a stop must see FREED, and whether that list can be trusted, from the running daemon's own list
 *  ([live], its /api/heads) and the ports splice.toml names ([tomlPorts]). Here since Nov 21, 2026, beside the ladder
 *  that reads it; the restart verb derived it before.
 *
 *  The union is deliberate: the running daemon's own list is authoritative, and the toml's ports are
 *  kept alongside it so a head the daemon failed to start — and therefore never lists — is still
 *  checked. Extra ports only ever make the stop check stricter. A refused /api/heads leaves the toml's ports to
 *  stand alone. [unseen] names why the list cannot be trusted: /api/heads could not be read and splice.toml names no
 *  port, so a head the running daemon holds would go unseen, or the daemon answered with a list this CLI could not
 *  read, which is a running daemon whose heads cannot be listed, so the scope stays degraded whatever the toml names.
 *  The caller announces the weakened check rather than let it pass as a clean stop. A daemon that answered an empty
 *  list runs no head, a providers-only file's daemon (0.7.0), so there is no head port to see and nothing to warn of:
 *  until Nov 30, 2026 that case warned on every restart of such an install. */
internal class StopScope(live: Reading<List<Int>>, tomlPorts: List<Int>) {
    val ports: List<Int> = ((live as? Reading.Answered)?.value.orEmpty() + tomlPorts).distinct()
    val unseen: String? = when {
        live is Reading.Malformed -> "/api/heads answered with a list this CLI cannot read"
        live is Reading.Refused && ports.isEmpty() -> "/api/heads did not answer and splice.toml names no head port"
        else -> null
    }
    val degraded: Boolean get() = unseen != null
}

// 60s: the daemon's cooperative cap is STOP_DEADLINE_MS (55s) and its halt(0) floor sits at
// STOP_DEADLINE_MS + TEARDOWN_TAIL_GRACE_MS (57s). At 32 polls this rung once expired at EXACTLY
// 8s, so a daemon using its full budget was SIGTERM'd mid drain()/lock.close() tail — re-entering
// shutdown() and arming a second watchdog that can halt the very drain it was waiting on.
// Waiting past the floor means the cooperative path wins whenever it is going to win at all.
//
// V4-74: the rung grew with the whole ladder because the daemon now DRAINS IN-FLIGHT TURNS for up
// to 45s — a restart that holds for a live turn is the feature, and this poll is what lets the
// operator's `splice restart` sit through it instead of escalating to SIGTERM at 11s.
internal const val GRACEFUL_POLLS = 240
internal const val SIGTERM_POLLS = 248 // 62s: past the 57s halt(0) floor the SIGTERM hook guarantees
private const val SIGKILL_POLLS = 12 // 3s: kernel teardown + port release

// HTTP_OK and HTTP_LAST_SUCCESS stay local: HttpStatus declares no 2xx constant, and the wall is
// silent on them. The two ERROR statuses below are gone — they read HttpStatus now.
private const val HTTP_OK = 200
private const val HTTP_LAST_SUCCESS = 299
private const val POLL_INTERVAL_MS = 250L

// why: matches ServerListener's 5s Netty stop timeout so the CLI waits out listener teardown after drain_seconds.
private const val SERVER_CLOSE_MARGIN_S = 5L
