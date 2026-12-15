// NEW: the control-plane ROLES the daemon injects into the control server, named (HD-22, wave 4b).
//
// Every one of these exists because :daemon-control must NOT depend on :app — the module law puts the
// control plane below the daemon that owns the heads, so each thing the server needs to know about
// the running daemon arrives as an injected question rather than a back-reference. Until now all
// five arrived as raw function types, declared twice each, with nothing but a shared parameter
// name to say they were the same question.
//
// WHY BY ROLE AND NEVER BY SHAPE, here: [FailedHeads] is `() -> Int`, as is
// [splice.upstream.retry.LiveLimit] one module over, and they are opposites — one REPORTS what already went
// wrong, the other BOUNDS what may happen next. [TopologyStale] and a liveness probe are both
// `() -> Boolean`. Naming the question is the only thing that keeps them apart.
package splice.app.control

import splice.core.server.UpstreamStateReading
import splice.core.topology.Topology
import splice.server.ServerMode
import splice.server.caller.NativeGymAdmission

/**
 * Live count of heads that failed to ASSEMBLE or start — a gauge, read fresh per request.
 *
 * The `/health` readiness protocol needs it to converge on a degraded boot instead of waiting
 * forever for a head that will never become ready. Note the invariant it participates in:
 * `readyHeads + failedHeads == configuredHeads`, and it holds only against the CONFIGURED total,
 * because an assembly-failed head is counted here and is never in the `heads` map at all.
 */
public fun interface FailedHeads {
    public operator fun invoke(): Int

    /** V4-394: each failed head's key and its boot reason, so `/health` can say which head is down
     *  and why; `splice status` read "ready" beside a skipped head without it. A count-only gauge
     *  names none. */
    public fun reasons(): Map<String, String> = emptyMap()
}

/**
 * V4-162: the sha-256 of the splice.toml version this daemon runs, read per /health request — the
 * booted bytes, or a later version whose only differences were context windows applied live. Doctor
 * compares it with the file it hashes, so it must move when the daemon takes an edit without a
 * restart, or the doctor would ask for one.
 */
public fun interface TopologyDigest {
    public operator fun invoke(): String
}

/**
 * The head keys whose end-to-end turn path is currently STALLED, as measured by the turn-path
 * probe — empty meaning nothing is stalled.
 *
 * The keys and not a count, deliberately: `/health` names the wedged head. This is the signal the
 * 91-hour wedge went undetected without, when `ok` was a hardcoded true (2026-08-12), and it is a
 * different and stronger claim than [FailedHeads] — a head can be up, ready and counted healthy
 * while no turn can complete through it.
 */
public fun interface TurnPathStalled {
    public operator fun invoke(): List<String>
}

/**
 * V4-417: each local head whose runtime did not answer at the daemon's last probe, head key to the
 * endpoint (`:8099`) it was asked on. Empty means every runtime answered, or none has been measured
 * yet or any more: a reader must not turn empty into a claim either way.
 *
 * Read per request from a background probe (LocalRuntimeWatch), never asked on the request path, so
 * `/health` and `/api/heads` answer in their usual time with a runtime down. It says nothing about the
 * daemon's own readiness, which is why `ok`, `readyHeads` and `failedHeads` never read it.
 */
public fun interface RuntimeNotAnswering {
    public operator fun invoke(): Map<String, String>
}

/**
 * The local heads [RuntimeNotAnswering] holds no reading for: every one before the watch's first probe
 * lands and after it died. The console reads these as checking, so an empty silent map is never read
 * as every runtime answering.
 */
public fun interface RuntimeUnread {
    public operator fun invoke(): Set<String>
}

/**
 * The body of one authenticated `/mgmt` route, run only AFTER the bearer key matched.
 *
 * That ordering is the type's whole content: everything mutating on the control plane is wrapped in
 * one of these, and a route that responded outside one would be reachable without the management
 * key. It returns Unit because it has already written the response itself.
 */
public fun interface MgmtRoute {
    public suspend operator fun invoke()
}

/** Outcome of a live in-process start or stop of team server mode from the control plane. */
internal data class ServerLifecycleOutcome(
    val started: Boolean,
    val running: Boolean,
    val restartRequired: Boolean,
    val reason: String? = null,
)

/** Nov 15, 2026: how the `/api/server` routes reach the daemon's server mode: asked at each request, since the daemon opens it after the control
 *  server is built, and a daemon whose splice.toml has no `[server]` never has one until configured and started. */
internal interface ServerModeSource {
    /** The running server mode, or null when this daemon has none. */
    fun mode(): ServerMode?

    /** The local control listener owns enrollment across live server-mode restarts. */
    fun bindGym(admission: NativeGymAdmission) = Unit

    /** Why [mode] is null, in words an operator can act on. */
    fun absent(): String

    /** Live external `[server.state]` reading when server mode is running and configured, else null. */
    fun availability(): UpstreamStateReading? = null

    /** The topology this server mode currently holds (booted or last started), or null in bare test fixtures. */
    fun configuredTopology(): Topology? = null

    /** Starts or restarts server mode live in-process against [topology]. */
    suspend fun startLive(topology: Topology): ServerLifecycleOutcome = ServerLifecycleOutcome(
        started = false,
        running = mode() != null,
        restartRequired = true,
        reason = "restart splice to start team server mode",
    )

    /** Stops the running server mode live in-process without shutting down the daemon. */
    suspend fun stopLive(): ServerLifecycleOutcome = ServerLifecycleOutcome(
        started = false,
        running = mode() != null,
        restartRequired = false,
        reason = "this daemon does not support stopping server mode live",
    )
}
