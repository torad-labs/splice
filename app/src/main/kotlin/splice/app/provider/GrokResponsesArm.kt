// PORT-OF: splice/app/Daemon.kt (ProviderAssembly.grokOAuthProvider) @ ed5c868 — invariants
// unchanged: grok via the SuperGrok/X-Premium+ browser OAuth (~/.grok/auth.json, Bearer +
// refresh) — the same Responses dialect + grok quirks, only the auth differs from the api-key path.
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import splice.app.provider.assembly.ResponsesTuning
import splice.auth.ProviderAccounts
import splice.auth.Wired
import splice.auth.WiredAccounts
import splice.auth.WiredAccountsRead
import splice.core.util.LogSink
import splice.oauth.grok.GrokRefresh
import splice.provider.grok.GrokProvider
import splice.provider.grok.GrokQuirks
import splice.storage.config.StatePaths

internal class GrokResponsesArm(
    probeScope: CoroutineScope,
    log: LogSink,
    grokRefresh: GrokRefresh,
    /** Names the head's own directory (V4-334: its reasoning outlives a restart). */
    statePaths: StatePaths,
    /** The Grok sign-ins, held once for every arm that serves Grok (ChatArm asks the same owner). */
    private val grokAccounts: GrokAccountWiring = GrokAccountWiring(probeScope, log, grokRefresh),
) {
    private val tuning = ResponsesTuning(statePaths)
    private val quirksOverlay = QuirksOverlay()

    // grok via the SuperGrok/X-Premium+ browser OAuth (~/.grok/auth.json, Bearer + refresh) — the
    // same Responses dialect + grok quirks, only the auth differs from the api-key path.
    internal fun grokOAuthProvider(ctx: ProviderBuild, label: String): Wired {
        val providerCfg = ctx.providerCfg
        val cfg = ctx.cfg
        val accounts = grokAccounts.accounts(ctx)
        val accountSource = ProviderAccounts(accounts, WiredAccountsRead { grokAccounts.accounts(ctx) })
        val auth = WiredAccounts.providerAccount(accounts).auth
        return Wired(
            GrokProvider(
                tuning = tuning.forHead(ctx, label, auth),
                reasoning = ReasoningWiring.settingsOf(cfg),
                quirks = quirksOverlay.responsesQuirks(providerCfg, GrokQuirks().defaultQuirks(), cfg),
            ),
            auth,
            accounts,
            accountSource = accountSource,
        )
    }
}
