// NEW: what the control plane needs to manage one head — the :core Head lifecycle handle plus
// the file-based truth sources (auth/usage/compact) it reads DIRECTLY, so a DOWN head still
// shows last-known state (the AGENTS.md contract). :daemon-control depends on :core only; :app supplies
// the concrete pieces. Config is one shared in-process service (no PATCH fanout — single JVM).
package splice.app.control

import splice.accounts.pool.HeadAccountAuthSource
import splice.accounts.pool.HeadAccountPoolSource
import splice.core.auth.AuthProvider
import splice.core.head.Head
import splice.core.model.ClientWindows
import splice.core.model.ModelCatalog
import splice.diagnostics.logs.HeadLogSource
import splice.head.ProviderRuntime
import splice.head.compact.HeadCompactSource
import splice.head.usage.AccountOnPlan
import splice.head.usage.NoPlans
import splice.head.wire.TraceSwitch
import splice.launch.KeyPresenceProbe
import splice.launch.LaunchSpec
import splice.usage.economics.HeadEconomicsSource
import splice.usage.perf.HeadPerfSource
import splice.usage.perf.PerfRowsSource
import splice.usage.quota.HeadUsageSource

// The per-capability sources this record composes live beside it, one file each: HeadUsageSource.kt,
// HeadCompactSource.kt, HeadEconomicsSource.kt, HeadLogSource.kt, HeadPerfSource.kt, HeadAccountPool.kt;
// [HeadSources] holds the file-backed ones together.
public data class ManagedHead(
    val head: Head,
    val auth: AuthProvider,
    val sources: HeadSources,
    /** Read when a usage view is drawn, so a threshold changed while splice runs governs the next view. */
    val usageWarning: UsageWarningSource,
    /** Present when this head can be launched as a Claude Code wrapper (P4-LAUNCH). */
    val launchSpec: LaunchSpec? = null,
    val authSurface: HeadAuthSurface = HeadAuthSurface(),
    val statusline: StatuslineContext = StatuslineContext(),
    // V4-127: the head's DECLARED model list (`HeadConfig.models`) and its provider key are
    // deliberately NOT fields here. Both were added first, and the constructor-width ratchet refused
    // the change: ManagedHead is already a recorded offender at 17 parameters and this grew it to 19
    // with a fourth subsystem, which the gate reads as WIDENED — "a recorded offender is DEBT, not
    // permission to keep adding parameters". Re-baselining would be the bypass that gate exists to
    // stop, so the two facts arrive through DeclaredModels instead: one injected role, assigned on
    // ControlServer after construction (the shape V4-136 gave `compaction`). A per-route input does
    // not belong on a whole-head record anyway.
    //
    // The route genuinely needs the declared list (a declared slot that resolved to NOTHING must
    // still be its own row, and only the declared list knows it was declared), so this is a move,
    // not a deletion.
)

/** The per-capability file-backed sources the control plane reads for one head, even when it is DOWN. */
public data class HeadSources(
    val usage: HeadUsageSource,
    val compact: HeadCompactSource,
    val logs: HeadLogSource,
    /** Per-turn perf telemetry rows for /api/perf; null = head has no perf sink wired. */
    val perf: HeadPerfSource? = null,
    /** v0.4.0 (FEATURES.md §3): the same rows with outcome tags, for the windowed summary. */
    val perfRows: PerfRowsSource? = null,
    /** Hourly quota rollup for /api/economics; null = head has no economics sink wired. */
    val economics: HeadEconomicsSource? = null,
    /** Whether this head records a trace of its next request; the capture switch moves it. Null = no trace store. */
    val trace: TraceSwitch? = null,
)

/** How one head authenticates, as the control plane reads it: dialect, live key state and OAuth accounts. */
public data class HeadAuthSurface(
    /** The auth dialect for HeadStatus.authKind (webui) — known at wiring time (chatgpt-oauth|api-key). */
    val authKind: String = "unknown",
    /** The provider's wire dialect as splice.toml spells it (openai-responses, openai-chat, anthropic-passthrough), for
     *  /api/heads; null where a head was wired without one. */
    val dialect: String? = null,
    /** DR-81: "does this head hold a working api key RIGHT NOW" — read per /launch, never frozen
     *  into the launch spec (the spec is assembled once at boot; `splice key set` promises live
     *  pickup, and a boot-frozen gate left the paste-your-key capture hook armed against a
     *  working credential). Default true = capture/advertiser stay disarmed, the safe side. */
    val keyPresence: KeyPresenceProbe = KeyPresenceProbe { true },
    /** Head-local OAuth account selections and quotas, projected without credential material. */
    val accountPool: HeadAccountPoolSource? = null,
    /** Per-account masked descriptions; never passed to the unauthenticated statusline. */
    val accountAuth: HeadAccountAuthSource? = null,
    /** Whether a plan covers an account's requests: the answer the rollup files each request by. */
    val plans: AccountOnPlan = NoPlans,
)

/** What the statusline route needs from one head to turn Claude Code's counts back into the row's units. */
public data class StatuslineContext(
    /** This head's model catalog, for the statusline: Claude Code reports every non-"[1m]" row
     *  against the PINNED row's window and splice scales the counts it sends back, so the blob
     *  Claude Code pipes to /statusline carries client units on a scaled row. The catalog is what
     *  turns them back into the row's declared window and its label. Null = render the blob as is. */
    val catalog: ModelCatalog? = null,
    /** Where the statusline route records each session's real window (`session_id` +
     *  `context_window_size` from the blob) so the head scales that session's counts against it.
     *  Null = a head that never learns (tests). */
    val clientWindows: ClientWindows? = null,
)

/** The usage levels at which a head is flagged as running hot. */
public data class UsageWarning(
    val warnPct: Int,
    val warnTokens5h: Long,
)

/** The warning thresholds as they are now: a usage view reads them when it is drawn. */
public fun interface UsageWarningSource {
    public fun read(): UsageWarning
}

// usage-gateway-turns (Nov 30, 2026): what the control plane reads of one provider the gateway serves, the gateway's
// counterpart of ManagedHead, built from the same HeadSources: the books a turn is written into, as the control plane's
// usage readers read them. Every turn runs through the gateway now, on its provider's runtime, and is booked under the
// provider's books key (BooksKeys). Heads are not supported any more, yet the usage, perf, economics and live-turn
// readers listed only the heads, so they answered zero for every turn the gateway served, and nothing at all for a
// provider with no head. They read these instead: one row per provider, keyed by its books key, whether or not a head
// of any name is left in splice.toml.

/** One provider's books, read under [key], the key they are kept under: the provider's own, or `providers.<provider>`
 *  when a head named like it serves another provider. [provider] is the provider's key in splice.toml, which every row
 *  read from these books carries as `provider`. */
internal data class GatewayBooks(
    val provider: String,
    val key: String,
    val sources: HeadSources,
    val usageWarning: UsageWarningSource,
    val billing: GatewayBilling,
    /** The runtime the provider's turns run through: its refusal (V4-398) and its inflight gate, read when asked. */
    val runtime: ProviderRuntime? = null,
    /** The provider's account pool as a read, null where it keeps none. */
    val accounts: HeadAccountPoolSource? = null,
)

/** How the provider is paid for: [authKind] as splice.toml spells it and its [family] (ProviderFamilyRule; `local` runs
 *  on this machine), which the readers' unpriced-turn reason reads, and the [catalog] whose rate card prices its turns. */
internal data class GatewayBilling(val authKind: String?, val family: String?, val catalog: ModelCatalog? = null)

/** The gateway's books of every provider it serves, read at call time: the providers serve only once the door opens,
 *  after the control plane is built. */
internal fun interface GatewayBooksSource {
    operator fun invoke(): List<GatewayBooks>
}
