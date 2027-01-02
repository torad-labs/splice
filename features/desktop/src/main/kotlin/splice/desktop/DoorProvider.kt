package splice.desktop

import io.ktor.server.application.ApplicationCall
import splice.accounts.pool.GatewayRoster
import splice.core.model.ModelCatalog
import splice.core.pool.PoolModelCoverage
import splice.core.topology.ChatEffortVocabularyConfig
import splice.core.usage.QuotaFull
import splice.head.GatewayTurn
import splice.head.ProviderHealth
import splice.usage.quota.HeadUsageSource

/** Whether a turn can run on a provider now. */
public sealed class ProviderLogin {
    public data object Ready : ProviderLogin()

    /** [reason] says what is missing and how to give it, in the words the person reads. */
    public data class Missing(public val reason: String) : ProviderLogin()
}

/** Pool-level model roster lookup for door catalog projection. */
public interface DoorPoolRosters {
    public fun owns(key: String): Boolean
    public fun coverage(key: String): PoolModelCoverage?
}

/** The door-facing read and turn contract of a provider the gateway serves. */
public interface DoorProvider {
    /** The provider's key in splice.toml: the name its selectors carry, `claude-<key>--<model>`. */
    public val key: String

    /** The key under which this provider's model roster and books are indexed (BooksKeys). */
    public val booksKey: String get() = key

    /** Whether it is a gateway this machine joined (`[join.<name>]`): its models keep the names that gateway gives them,
     *  and only callers on this machine run on it. */
    public val joined: Boolean get() = false

    /** The wire auth kind from splice.toml (e.g. `chatgpt-oauth`), or null for desktop-only/synthetic providers. */
    public val authKind: String? get() = null

    /** Its models under that prefix: the selectors, labels and windows, with the roster as the provider lists it now. */
    public val catalog: ModelCatalog

    /** Which model an Anthropic tier (opus, sonnet, haiku, fable) runs on here; empty where none is declared, and a tier
     *  then runs the session's current model. */
    public val tiers: Map<String, String>

    /** The model a session that names none runs on: the one declared, else the first declared or listed. */
    public val pinnedModel: String?

    /** The model explicitly set via `pinned_model` in splice.toml, or null when only falling back to the first model. */
    public val configuredPinnedModel: String? get() = null

    /** The wire dialect as splice.toml spells it, which Desktop's web search, fetch and files read. */
    public val dialect: String?

    /** The effort vocabulary the provider declares for the chat dialect: the levels its models are sent and the one
     *  they run at when none is asked. A model catalog row whose endpoint names no reasoning of its own publishes
     *  these as the row's reasoning levels, so a client's picker offers the effort the wire actually takes. */
    public val effortVocabulary: ChatEffortVocabularyConfig? get() = null

    /** The provider's explicit `quirks.reasoning_effort` setting. `false` takes reasoning levels off its models in
     *  the catalog, as it takes the effort off their requests, and nothing else does. `true` and `null` leave them: a
     *  model whose endpoint, [effortVocabulary] and known metadata name no levels is given `low`/`medium`/`high`,
     *  and `true` says so of one of Claude's own models too. */
    public val reasoningEffort: Boolean? get() = null

    /** Where the provider's plan windows are read, which the usage meter reads. */
    public val usage: HeadUsageSource

    /** Whether the provider is called with a login splice holds (a ChatGPT, Grok, Kimi or Muse sign-in, or accounts added
     *  to a Claude one), as against an API key or a local server: a login provider lists all its models in a picker, a
     *  key provider only the ones declared. */
    public val usesLogin: Boolean

    /** splice.toml's `picker`: false keeps its models out of `/model` (a named selector still runs), true lists every
     *  model its endpoint lists beside the declared ones, null leaves the door's own rule. */
    public val picker: Boolean? get() = null

    /** Whether the provider forwards a caller's own login rather than holding one (`claude`): a gateway turn on it runs
     *  on the accounts added to splice. */
    public val forwardsClientAuth: Boolean

    /** The largest request body this provider's turns take, in bytes. */
    public val maxRequestBytes: Int

    /** The client timeout a session must outlive to see a turn here end, in milliseconds
     *  (UpstreamFaultPlan.clientWallMs): a launch on the door plants the longest of its providers' (#791). Null for a
     *  provider whose turns run elsewhere and hold no wall of splice's. */
    public val clientWallMs: Long? get() = null

    /** How long reading one request body may take, in milliseconds: the gateway reads a turn's body itself, to route it,
     *  and holds it to the bounds the provider's turns are held to. */
    public val requestReadTimeoutMs: Long

    /** The plan window the provider reads fully used now, if one is: a reading a picker says beside the model. */
    public fun quotaFull(): QuotaFull?

    /** The base URL of the runtime that serves it, for a local provider (`local = true`, or openai-chat on loopback);
     *  null for a provider reached over a vendor's API. Whether that runtime would serve a turn now is its own word. */
    public val localRuntimeUrl: String? get() = null

    /** Live selection evidence after login succeeds; null when the runtime exposes no account standing. */
    public suspend fun accounts(nowSeconds: Long): GatewayRoster? = null

    /** Its error counters since the daemon started it, which `splice doctor` reports per provider; null where no
     *  runtime of splice's runs its turns. */
    public fun health(): ProviderHealth? = null

    /** Whether a turn can run on it now, and why not when it cannot (the provider login state). */
    public suspend fun login(): ProviderLogin

    public suspend fun serve(call: ApplicationCall, turn: GatewayTurn)

    public suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn)

    /** How an OpenAI Responses request is sent on to the provider as it came, for a provider whose upstream speaks
     *  Responses; null for every other, which the gateway's Responses route does not serve. */
    public val responses: DoorResponses? get() = null
}

/** A provider's side of the gateway's Responses route. */
public interface DoorResponses {
    /** [turn]'s body, a Responses request naming the model as the provider runs it, answered into [call] with the
     *  upstream's own stream. */
    public suspend fun relay(call: ApplicationCall, turn: GatewayTurn)
}

/** The providers the gateway serves now, read when asked and never copied. */
public fun interface DoorProviders {
    public operator fun invoke(): List<DoorProvider>

    /** The providers splice.toml declares that could not be built, each with why: `splice status` and `splice doctor`
     *  say them on the provider's row (Nov 30, 2026), where the daemon's log alone used to. */
    public fun unbuilt(): Map<String, String> = emptyMap()

    /** Enabled providers not yet serving (e.g. awaiting async discovery) whose saved selectors stay reserved. */
    public fun pendingKeys(): Set<String> = emptySet()
}
