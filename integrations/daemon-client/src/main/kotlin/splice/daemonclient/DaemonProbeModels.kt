// DTOs for the daemon HTTP probes, split from DaemonProbe's behavior.
package splice.daemonclient

import splice.core.auth.CredentialVerdict
import splice.core.head.HeldTurnReading
import splice.core.head.TraceSetting
import splice.core.topology.SwitchedOff
import splice.core.usage.QuotaFull

/** JW-02: what /health actually says — the version AND the head counters the launch shim
 *  already waits on. */
public data class HealthView(
    public val version: String?,
    public val ok: Boolean? = null,
    public val heads: HealthHeads,
    public val topology: HealthTopology = HealthTopology(),
    public val client: HealthClient = HealthClient(),
    public val turns: HealthTurns = HealthTurns(),
    public val process: HealthProcess = HealthProcess(),
) {
    public val turnPathStalled: List<String> get() = turns.stalled
    public val quota: HealthQuota get() = turns.quota
    public val held: Map<String, List<HeldTurnReading>> get() = turns.held
}

/** #523: which process answered, and the marker of the launcher supervising it, which can start a next daemon
 *  beside it; null under no such launcher. [pid] is null from a daemon that does not say. [wantsLauncher] marks the
 *  only launcher this daemon hands over under. */
public data class HealthProcess(
    public val pid: Long? = null,
    public val launcher: String? = null,
    public val wantsLauncher: String? = null,
)

/** Per-head current turn health: stalled paths, quota readings, retained holds, and (2026-11-09 audit) each head
 *  refusing every request, keyed to the reason it last refused one (`refusingHeads`). */
public data class HealthTurns(
    public val stalled: List<String> = emptyList(),
    public val quota: HealthQuota = HealthQuota(),
    public val held: Map<String, List<HeldTurnReading>> = emptyMap(),
    public val refusing: Map<String, String> = emptyMap(),
)

/** What /health says about the Claude Code sessions the daemon serves: [versionWarning], the aggregate version
 *  drift (`clientVersionWarning`), and [mcpHub], whether their MCP servers run under the hub. Each is null when
 *  the daemon does not say. */
public data class HealthClient(
    public val versionWarning: String? = null,
    public val mcpHub: HealthMcpHub? = null,
)

/** The daemon's boot decision on the MCP hub: [on], or off with [offReason], in the words its hub routes'
 *  503 gives. */
public data class HealthMcpHub(public val on: Boolean, public val offReason: String? = null)

/** What /health counts of the heads: how many are configured, how many are ready and how many failed to boot,
 *  each null when the daemon does not say. [failedReasons] is V4-394: each failed head's key and boot reason;
 *  empty on a healthy boot or an older daemon. */
public data class HealthHeads(
    public val total: Int?,
    public val ready: Int?,
    public val failed: Int?,
    public val failedReasons: Map<String, String> = emptyMap(),
)

/** Which topology the daemon runs: its digest, and whether the config file has changed since. Each is null when
 *  the daemon does not say. */
public data class HealthTopology(
    public val digest: String? = null,
    public val stale: Boolean? = null,
    public val switchedOff: List<SwitchedOff> = emptyList(),
)

/** V4-452: what /health says about each head's quota, the two facts kept apart. [refusedUntil] is the reset of
 *  a refusal the head HOLDS, epoch seconds (`quotaResetAtEpochSeconds`); [full] is the provider's reading when
 *  it names a window fully used, beside a head that stays ready (`quotaFull`). Both empty for ready heads or an
 *  older daemon. */
public data class HealthQuota(
    public val refusedUntil: Map<String, Long> = emptyMap(),
    public val full: Map<String, QuotaFull> = emptyMap(),
)

/** JW-05: the per-head runtime counters from /api/heads (bearer-guarded) — the
 *  local-origin vs provider-error split G20 built for exactly this diagnosis. */
public data class HeadRuntime(
    public val key: String,
    public val localOriginErrors: Long,
    public val providerErrors: Long,
    public val rateLimit: splice.core.head.RateLimitHealth? = null,
)

/** The effective head-only trace switch this running head booted with. */
public data class HeadTrace(override val enabled: Boolean) : TraceSetting

/** V4-230: what a /health probe found, each case its own. The probe read a refused connection, a
 *  timeout and a non-2xx alike as nothing answering, so a daemon too busy to answer inside
 *  the liveness window read "stopped" in doctor; in the console's own doctor, whose request that
 *  busy daemon was serving, 3 page loads in 6 said so (2026-09-25). */
public sealed class HealthProbe {
    /** A splice-shaped listener answered, with [view]. */
    public data class Up(public val view: HealthView) : HealthProbe()

    /** Something accepted the connection and gave no answer within [waitedMs]. */
    public data class Slow(public val waitedMs: Int) : HealthProbe()

    /** Nothing listens on the port. */
    public data object Down : HealthProbe()

    /** A listener answered, but not with splice's /health; [detail] says how. */
    public data class Odd(public val detail: String) : HealthProbe()
}

/** One head's credential as the DAEMON sees it. [verdict] is what upstream last said about a
 *  forwarded credential (V4-220 item 6b); [CredentialVerdict.Held] from a daemon that predates it
 *  (sent none), and [CredentialVerdict.Unverified] for one this build cannot read (V4-293). */
public data class HeadAuthSeen(public val present: Boolean, public val verdict: CredentialVerdict)
