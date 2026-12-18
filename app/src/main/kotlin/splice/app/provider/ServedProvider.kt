// NEW: gateway-no-heads. A provider the gateway serves, as the gateway reads it: what its lineup, routing and pickers
// ask of a provider, and the two calls that run a turn on it. Read from the provider alone (its config, its credential,
// its roster), never from a head block, so a splice.toml with no [heads.*] lists and serves every provider. The gateway
// depends on this and nothing behind it; the provider's runtime, books and credential owner are the implementation's.
package splice.app.provider

import io.ktor.server.application.ApplicationCall
import splice.accounts.pool.GatewayRoster
import splice.app.control.GatewayBooks
import splice.app.control.ManagedHead
import splice.core.model.ModelCatalog
import splice.core.topology.ChatEffortVocabularyConfig
import splice.core.usage.QuotaFull
import splice.head.GatewayTurn
import splice.head.ProviderHealth
import splice.usage.quota.HeadUsageSource

internal interface ServedProvider {
    /** The provider's key in splice.toml: the name its selectors carry, `claude-<key>--<model>`. */
    val key: String

    /** The key under which this provider's model roster and books are indexed (BooksKeys). */
    val booksKey: String get() = key

    /** The wire auth kind from splice.toml (e.g. `chatgpt-oauth`), or null for desktop-only/synthetic providers. */
    val authKind: String? get() = null

    /** Its models under that prefix: the selectors, labels and windows, with the roster as the provider lists it now. */
    val catalog: ModelCatalog

    /** Which model an Anthropic tier (opus, sonnet, haiku, fable) runs on here; empty where none is declared, and a tier
     *  then runs the session's current model. */
    val tiers: Map<String, String>

    /** The model a session that names none runs on: the one declared, else the first declared or listed. */
    val pinnedModel: String?

    /** The model explicitly set via `pinned_model` in splice.toml, or null when only falling back to the first model. */
    val configuredPinnedModel: String? get() = null

    /** The wire dialect as splice.toml spells it, which Desktop's web search, fetch and files read. */
    val dialect: String?

    /** The effort vocabulary the provider declares for the chat dialect: the levels its models are sent and the one
     *  they run at when none is asked. A model catalog row whose endpoint names no reasoning of its own publishes
     *  these as the row's reasoning levels, so a client's picker offers the effort the wire actually takes. */
    val effortVocabulary: ChatEffortVocabularyConfig? get() = null

    /** The provider's explicit `quirks.reasoning_effort` setting. `false` takes reasoning levels off its models in
     *  the catalog, as it takes the effort off their requests, and nothing else does. `true` and `null` leave them: a
     *  model whose endpoint, [effortVocabulary] and known metadata name no levels is given `low`/`medium`/`high`,
     *  and `true` says so of one of Claude's own models too. */
    val reasoningEffort: Boolean? get() = null

    /** Where the provider's plan windows are read, which the usage meter reads. */
    val usage: HeadUsageSource

    /** The books its turns are written into, as the control plane's usage, perf, economics and live-turn readers read
     *  them (GatewayBooks); null for a provider whose turns run elsewhere and keep none of splice's. */
    val books: GatewayBooks? get() = null

    /** What the control plane's acts reach when they name this provider (sign-in, its accounts, its live turns and their
     *  stop, its trace, wire, capture and logs): the runtime that carries its turns, keyed by [booksKey], and the config
     *  layer it reads. Null for a provider whose turns run elsewhere, which splice holds nothing of to act on. */
    val target: ServedTarget? get() = null

    /** Whether the provider is called with a login splice holds (a ChatGPT, Grok, Kimi or Muse sign-in, or accounts added
     *  to a Claude one), as against an API key or a local server: a login provider lists all its models in a picker, a
     *  key provider only the ones declared. */
    val usesLogin: Boolean

    /** Whether the provider forwards a caller's own login rather than holding one (`claude`): a gateway turn on it runs
     *  on the accounts added to splice. */
    val forwardsClientAuth: Boolean

    /** The largest request body this provider's turns take, in bytes. */
    val maxRequestBytes: Int

    /** The client timeout a session must outlive to see a turn here end, in milliseconds
     *  (UpstreamFaultPlan.clientWallMs): a launch on the door plants the longest of its providers' (#791). Null for a
     *  provider whose turns run elsewhere and hold no wall of splice's. */
    val clientWallMs: Long? get() = null

    /** How long reading one request body may take, in milliseconds: the gateway reads a turn's body itself, to route it,
     *  and holds it to the bounds the provider's turns are held to. */
    val requestReadTimeoutMs: Long

    /** The plan window the provider reads fully used now, if one is: a reading a picker says beside the model. */
    fun quotaFull(): QuotaFull?

    /** The base URL of the runtime that serves it, for a local provider (`local = true`, or openai-chat on loopback);
     *  null for a provider reached over a vendor's API. Whether that runtime would serve a turn now is its own word. */
    val localRuntimeUrl: String? get() = null

    /** Live selection evidence after login succeeds; null when the runtime exposes no account standing. */
    suspend fun accounts(nowSeconds: Long): GatewayRoster? = null

    /** Its error counters since the daemon started it, which `splice doctor` reports per provider; null where no
     *  runtime of splice's runs its turns. */
    fun health(): ProviderHealth? = null

    /** Whether a turn can run on it now, and why not when it cannot ([ProviderLogins]). */
    suspend fun login(): ProviderLogin

    suspend fun serve(call: ApplicationCall, turn: GatewayTurn)

    suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn)
}

/** The providers the gateway serves now, read when asked and never copied. */
internal fun interface ServingProviders {
    operator fun invoke(): List<ServedProvider>

    /** The providers splice.toml declares that could not be built, each with why: `splice status` and `splice doctor`
     *  say them on the provider's row (Nov 30, 2026), where the daemon's log alone used to. */
    fun unbuilt(): Map<String, String> = emptyMap()

    /** Enabled providers not yet serving (e.g. awaiting async discovery) whose saved selectors stay reserved. */
    fun pendingKeys(): Set<String> = emptySet()
}

/** What an act reaches for one provider the gateway serves: [managed], the record of the runtime that carries its
 *  turns, keyed by the key its books are kept under (BooksKeys), which is the provider's own key in splice.toml unless
 *  a head of that name serves another provider; [configLayer], the config layer that runtime reads
 *  (`providers.<name>`), where a head reads its own key's; and [command], the name a person types for it where that is
 *  not its key: `claude` for the provider that forwards Claude Code's login, the name `splice login` and the console
 *  reach it by. A name reaches a head's command before it reaches this one. */
internal data class ServedTarget(val managed: ManagedHead, val configLayer: String, val command: String? = null)

/** The providers the gateway serves, read at call time: they serve once the door opens, after the heads. */
internal fun interface ServedTargets {
    operator fun invoke(): List<ServedTarget>
}
