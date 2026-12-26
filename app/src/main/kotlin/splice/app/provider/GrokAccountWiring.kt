// NEW: v0.4.0 FEATURES.md §11 — the Grok OAuth account pool wired once, for both dialects Grok
// rides (openai-chat in ChatArm, Responses in GrokResponsesArm). The two arms carried this code
// twice (review 2026-09-14); the refresh, the head-scoped log and the discovery are one seam now.
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import splice.app.provider.assembly.OAuthAccountWiring
import splice.auth.WiredAccount
import splice.core.topology.AuthKind
import splice.core.util.LogSink
import splice.dialect.chat.ChatCapabilityQuirks
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.ChatReasoningQuirks
import splice.oauth.OAuthAccountFiles
import splice.oauth.grok.GrokRefresh
import splice.provider.grok.GrokAuthProvider
import splice.provider.grok.GrokOAuthEndpoints
import splice.provider.grok.GrokQuirks
import java.nio.file.Path

internal class GrokAccountWiring(
    private val probeScope: CoroutineScope,
    log: LogSink,
    private val grokRefresh: GrokRefresh,
    accountFiles: OAuthAccountFiles = OAuthAccountFiles(),
) {
    private val logins = OAuthAccountWiring(AuthKind.GrokOAuth, log, accountFiles)

    /** Both dialects draw from the same sign-ins, even across different routes. */
    fun accounts(ctx: ProviderBuild, primaryPath: Path = logins.primaryFile(ctx)): List<WiredAccount> {
        val tokenUrl = GrokOAuthEndpoints.tokenUrl(System::getenv)
        return logins.discover(ctx, primaryPath).map { login ->
            login.wire {
                GrokAuthProvider(
                    authPath = login.path,
                    authCacheMs = ctx.cfg.authCacheMs,
                    refreshCall = { refreshToken -> grokRefresh.refresh(tokenUrl, refreshToken) },
                    prefetchScope = probeScope,
                    log = login.headLog,
                )
            }
        }
    }
}

/** grok-oauth chat dialect profile — xAI floor, session cache prefix, usage frames, xhigh models. */
internal class GrokChatQuirks {
    fun profile(key: String, label: String): ChatQuirks = ChatQuirks(
        providerTag = key,
        sessionCacheKeyPrefix = label,
        emitUsageInStream = true,
        capabilities = ChatCapabilityQuirks(
            minImageEdgePx = GrokQuirks().defaultQuirks().request.minImageEdgePx,
        ),
        reasoning = ChatReasoningQuirks(
            xhighModels = GrokQuirks().xhighModels(),
        ),
    )
}
