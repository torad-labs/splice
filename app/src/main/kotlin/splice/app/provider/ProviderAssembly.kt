// PORT-OF: splice/app/Daemon.kt (ProviderAssembly.buildProvider + collaborator wiring) @ ed5c868 —
// dispatch selects an arm by dialect, credentials by auth kind, and Kimi compatibility defaults by
// provider ID. [probeScope] is the daemon's OWN scope, passed by reference to every prefetching
// OAuth provider; Daemon.stop() cancels exactly that scope. Constructing another scope here would
// leave those prefetch coroutines alive after stop().
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import splice.app.TokenUrlRefreshCall
import splice.app.provider.muse.MuseResponsesArm
import splice.auth.Wired
import splice.auth.WiredAccount
import splice.core.topology.AuthCompatibility
import splice.core.topology.Dialect
import splice.core.util.LogSink
import splice.oauth.grok.GrokRefresh
import splice.server.pool.UpstreamPools
import splice.storage.config.StatePaths
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The dialect/auth/provider-ID dispatch: everything that turns one head's resolved [ProviderBuild]
 * into the provider + auth pair it serves with. [probeScope] is the daemon's OWN scope, passed by
 * reference on purpose — see file header.
 */
internal class ProviderAssembly(
    statePaths: StatePaths,
    private val probeScope: CoroutineScope,
    private val log: LogSink,
    private val refreshCall: TokenUrlRefreshCall,
    private val museArm: MuseResponsesArm = MuseResponsesArm(statePaths, log, probeScope),
    private val claudeAccounts: ClaudeAccountWiring = ClaudeAccountWiring(statePaths, log),
    private val claudeChanges: splice.auth.claude.ClaudePoolChanges = splice.auth.claude.ClaudePoolChanges(),
    performance: splice.usage.observability.PerfTelemetry? = null,
    served: splice.sessions.registry.ServedLaunchRows? = null,
) {
    /** gpt-speed: each Claude Code session's speed, kept across restarts, read by every ChatGPT head's turns and set by
     *  the speed hook (the daemon's one record). */
    internal val sessionSpeeds = splice.storage.speed.SessionSpeeds(statePaths.sessionSpeedsFile, log)

    private val kimiArm = KimiPassthroughArm(probeScope, log)
    private val grokRefresh = GrokRefresh(log)
    private val grokAccounts = GrokAccountWiring(probeScope, log, grokRefresh)
    private val passthroughAssembly = PassthroughAssembly()

    /** Server mode (F4): the pools of the providers that list upstreams, which server mode reads. */
    internal val upstreamPools = UpstreamPools(probeScope, log)
    private val chatArm = ChatArm(probeScope, log, grokRefresh, upstreamPools, grokAccounts)
    internal val claudePoolChanges = claudeChanges
    private val passthroughArm = PassthroughArm(passthroughAssembly, claudeAccounts, claudePoolChanges)

    internal fun claudeAccounts(head: String, auth: splice.core.auth.RefreshableAuthProvider): List<WiredAccount> =
        claudeAccounts.accounts(head, auth)

    internal fun claudeCanonicalKey(head: String): String? = claudeAccounts.canonicalKey(head)

    internal fun claudeServingHeads(head: String): Set<String> = claudeAccounts.servingHeads(head)
    private val grokResponsesArm = GrokResponsesArm(probeScope, log, grokRefresh, statePaths, grokAccounts)
    private val apiKeyResponsesArm = ApiKeyResponsesArm(statePaths)
    private val codexResponsesArm = CodexResponsesArm(
        statePaths,
        probeScope,
        log,
        refreshCall,
        sessionSpeeds,
        codeMode = CodexCodeModeAssembly(statePaths, probeScope, log, served = served, performance = performance),
    )
    internal val codeModeControls get() = codexResponsesArm.codeModeControls
    internal val codeModeCatalogs get() = codexResponsesArm.codeModeCatalogs
    private val responsesArm = ResponsesArm(grokResponsesArm, apiKeyResponsesArm, codexResponsesArm)
    private val legacyMuseDialectLogged = AtomicBoolean()
    private val legacyMuseBaseLogged = AtomicBoolean()

    // The dispatch that makes the daemon genuinely multi-provider: codex (responses+oauth), grok
    // (responses or chat + grok-oauth), openai-platform (responses+api-key, hash cache key),
    // and ANY openai-compatible vendor (chat dialect + api-key) — the last is pure TOML, zero code.
    internal fun buildProvider(ctx: ProviderBuild): Wired {
        requireCompatibleAuth(ctx)
        val label = ctx.head.claude.command ?: ctx.key
        if (ctx.providerCfg.auth.kind == MUSE_OAUTH) return museArm.museOauthProvider(museCompatible(ctx), label)
        if (ctx.providerCfg.auth.kind == KIMI_OAUTH) return kimiArm.kimiOauthProvider(ctx, label)
        return when (ctx.providerCfg.dialect) {
            Dialect.OPENAI_RESPONSES -> responsesArm.responsesProvider(ctx, label)
            Dialect.OPENAI_CHAT -> chatArm.chatProvider(ctx, label)
            // anthropic-passthrough: provider id kimi (not client) is the Moonshot api-key path.
            // CLIENT stays on PassthroughArm so a kimi-named client head does not grow X-Msh headers.
            Dialect.ANTHROPIC_PASSTHROUGH ->
                if (ctx.head.provider == "kimi" && ctx.providerCfg.auth.kind != CLIENT) {
                    kimiArm.kimiApiKeyProvider(ctx, label)
                } else {
                    passthroughArm.passthroughProvider(ctx, label)
                }
        }
    }

    /** Older Muse topology still boots on Responses while doctor names both declarations to fix. */
    private fun museCompatible(ctx: ProviderBuild): ProviderBuild {
        val declared = ctx.providerCfg
        if (declared.dialect == Dialect.ANTHROPIC_PASSTHROUGH &&
            legacyMuseDialectLogged.compareAndSet(false, true)
        ) {
            log(
                "[muse][boot] stale dialect = \"anthropic-passthrough\"; serving Muse on Responses; " +
                    "set dialect = \"openai-responses\" in [providers.muse]\n",
            )
        }
        val base = declared.baseUrl.trimEnd('/')
        val responsesBase = if (base.endsWith("/v1")) base else "$base/v1"
        if (responsesBase != base && legacyMuseBaseLogged.compareAndSet(false, true)) {
            log(
                "[muse][boot] stale base_url without /v1; serving Muse at /v1/responses; " +
                    "set base_url = \"$responsesBase\" in [providers.muse]\n",
            )
        }
        return ctx.copy(providerCfg = declared.copy(dialect = Dialect.OPENAI_RESPONSES, baseUrl = responsesBase))
    }

    /** A pairing [AuthCompatibility] refuses never reaches here: the boot names it first. This is the invariant. */
    private fun requireCompatibleAuth(ctx: ProviderBuild) {
        val refusal = AuthCompatibility.refusal(ctx.key, ctx.head.provider, ctx.providerCfg)
        require(refusal == null) { refusal.orEmpty() }
    }
}
