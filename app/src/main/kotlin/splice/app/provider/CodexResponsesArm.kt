// NEW: Codex owns its Responses path: ChatGPT OAuth accounts, token refresh, and code-mode bridge.
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import splice.app.TokenUrlRefreshCall
import splice.app.provider.assembly.OAuthAccountWiring
import splice.app.provider.assembly.ResponsesTuning
import splice.auth.ProviderAccounts
import splice.auth.Wired
import splice.auth.WiredAccount
import splice.auth.WiredAccounts
import splice.auth.WiredAccountsRead
import splice.core.speed.SpeedCatalog
import splice.core.topology.AuthKind
import splice.core.util.LogSink
import splice.provider.codex.CodexListedLite
import splice.provider.codex.CodexProvider
import splice.provider.codex.CodexQuirks
import splice.provider.codex.auth.CodexAuthProvider
import splice.provider.codex.auth.CodexOAuthEndpoints
import splice.provider.codex.speed.CodexSpeed
import splice.storage.config.StatePaths
import splice.storage.speed.SessionSpeeds

internal class CodexResponsesArm(
    statePaths: StatePaths,
    private val probeScope: CoroutineScope,
    log: LogSink,
    private val refreshCall: TokenUrlRefreshCall,
    /** gpt-speed: each Claude Code session's speed, which every request of a session asks the backend for. */
    private val speeds: SessionSpeeds = SessionSpeeds(),
    /** Code mode's half of the arm: each head's bridge and model lists, and the daemon's one liveness poller. */
    private val codeMode: CodexCodeModeAssembly = CodexCodeModeAssembly(statePaths, probeScope, log),
) {
    internal val codeModeControls get() = codeMode.controls
    internal val codeModeCatalogs get() = codeMode.catalogs

    private val tuning = ResponsesTuning(statePaths)
    private val quirksOverlay = QuirksOverlay()
    private val logins = OAuthAccountWiring(AuthKind.ChatgptOAuth, log)

    internal fun codexOAuthProvider(ctx: ProviderBuild, label: String): Wired {
        val key = ctx.key
        val providerCfg = ctx.providerCfg
        val cfg = ctx.cfg
        val accounts = codexAccounts(ctx)
        val accountSource = ProviderAccounts(accounts, WiredAccountsRead { codexAccounts(ctx) })
        val auth = WiredAccounts.providerAccount(accounts).auth
        return Wired(
            CodexProvider(
                tuning = tuning.forHead(ctx, label, auth),
                reasoning = ReasoningWiring.settingsOf(cfg),
                // the backend's list decides each model's shape; the name pattern only where none is known (fix 5)
                quirks = quirksOverlay.responsesQuirks(providerCfg, CodexQuirks().defaultQuirks(), cfg)
                    .withListedLite(CodexListedLite(ctx.roster.discovered, key)),
                // codex-rs sends it on every request of a ChatGPT sign-in; only a config that turns it off keeps it off.
                accountIdHeader = providerCfg.quirks.accountIdHeader ?: true,
                codeMode = codeMode.wiring(ctx),
                // gpt-speed: the session's tier, as Codex asks for it, where the turn's model lists it in the catalog
                speed = CodexSpeed(speeds, SpeedCatalog(ctx.roster.discovered), key),
            ),
            auth,
            accounts,
            accountSource = accountSource,
        )
    }

    private fun codexAccounts(ctx: ProviderBuild): List<WiredAccount> {
        // Refresh hits the OAuth issuer's token endpoint, not the API base_url.
        val tokenUrl = CodexOAuthEndpoints.tokenUrl(System::getenv)
        return logins.discover(ctx).map { login ->
            login.wire {
                CodexAuthProvider(
                    authPath = login.path,
                    authCacheMs = ctx.cfg.authCacheMs,
                    refreshCall = { refreshToken -> refreshCall(tokenUrl, refreshToken) },
                    prefetchScope = probeScope,
                    log = login.headLog,
                )
            }
        }
    }
}
