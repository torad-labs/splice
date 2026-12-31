// NEW: LAYOUT-01 — the head facts the usage routes consume: the quota snapshot, the perf and economics
// reads, and what the statusline renders with. The control plane adapts its wider ManagedHead into this
// projection, so the usage feature never depends upward on the control plane.
package splice.usage

import splice.accounts.pool.HeadAccountPoolSource
import splice.core.head.HeldSayings
import splice.core.model.ModelCatalog
import splice.storage.model.ClientWindows
import splice.usage.economics.HeadEconomicsSource
import splice.usage.perf.HeadPerfSource
import splice.usage.perf.PerfRowsSource
import splice.usage.quota.HeadUsageSource

/** One head as the usage surfaces see it. Built per request by the adapter, never cached: [label]
 *  follows a runtime rename (DR-22a), and a projection captured at boot would freeze it. */
public data class UsageHead(
    /** The topology's key for this head — the name every payload is keyed by. */
    val key: String,
    val label: String,
    val usage: HeadUsageSource,
    val warn: UsageHeadWarn,
    val sinks: UsageHeadSinks = UsageHeadSinks(),
    val statusline: UsageHeadStatusline = UsageHeadStatusline(),
    /** V4-240: the head forwards the client's own Anthropic login (auth kind `client`), so its
     *  upstream is Anthropic and the figure Claude Code prices at Anthropic's card is this head's. */
    val anthropicUpstream: Boolean = false,
)

/** The thresholds at which a head's usage turns to a warning. */
public data class UsageHeadWarn(
    val warnPct: Int,
    val warnTokens5h: Long,
)

/** The reads a head wires for the usage surfaces. Each is null when the head has no such sink wired. */
public data class UsageHeadSinks(
    /** Per-turn perf telemetry rows for /api/perf; null = head has no perf sink wired. */
    val perf: HeadPerfSource? = null,
    /** The same rows with outcome tags, for the windowed summary and the per-turn view. */
    val perfRows: PerfRowsSource? = null,
    /** Hourly quota rollup for /api/economics; null = head has no economics sink wired. */
    val economics: HeadEconomicsSource? = null,
    /** Head-local OAuth account selections and quotas, projected without credential material. */
    val accountPool: HeadAccountPoolSource? = null,
)

/** What the statusline needs of a head to put the client's units back into the row's window. */
public data class UsageHeadStatusline(
    /** Turns the statusline blob's client units back into the row's declared window and label. */
    val catalog: ModelCatalog? = null,
    /** Where the statusline records each session's real window. Null = a head that never learns. */
    val clientWindows: ClientWindows? = null,
    /** What the turns the head holds say now, so a session whose turn is held reads it on its bar. Null = a head that
     *  holds none. */
    val held: HeldSayings? = null,
)

/** Every provider the gateway serves, read at CALL time: each row is keyed by the key its books are kept under (the
 *  provider's own unless a legacy head took that name) and labelled with the provider's name, which the payloads carry
 *  as `provider`. */
public fun interface UsageHeads {
    public fun all(): List<UsageHead>

    /** V4-398: milliseconds until the head's provider stops refusing turns, 0 when it is not
     *  refusing or names no instant. Read at call time like [all], keyed by [UsageHead.key]. */
    public fun providerResetForMs(key: String): Long = 0L
}

/** The heads a by-name usage route resolves to: a KEY match first, then every wrapper-command (label)
 *  match. The caller decides what none and several mean — the lookup stays the control plane's, so
 *  every capability resolves a name the same way. */
public fun interface UsageHeadLookup {
    public fun byName(name: String): List<UsageHead>

    /** The heads [name] resolves to, each reading what [session]'s own turns left: a head's turns can run in two places,
     *  on its own port and on its provider in the gateway. The status line asks this one. */
    public fun forSession(name: String, session: String?): List<UsageHead> = byName(name)

    /** Provider billing facts, keyed by the resolved head, independent of quota or account metadata. */
    public fun billing(key: String): UsageBilling? = null

    /** What [name] names that no provider's books answer for: a head on the caller's own Claude login, whose turns are
     *  booked under its own key, and a command a person removed (by key or wrapper command), whose rows stay on disk.
     *  Only the by-name turns read asks. */
    public fun unlisted(name: String): List<UsageHead> = emptyList()
}

/** How the configured provider runs; declared token rates remain equivalent API estimates for every kind. */
public enum class UsageBilling { API_RATE, SUBSCRIPTION, LOCAL_RUNTIME }
