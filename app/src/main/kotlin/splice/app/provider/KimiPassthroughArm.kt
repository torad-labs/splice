// NEW: Kimi owns its passthrough headers, Moonshot quirks base, and device-identity wiring.
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import splice.core.config.StatePaths
import splice.core.util.LogSink
import splice.dialect.anthropic.IdentityHeaders
import splice.oauth.kimi.KimiRefresh
import splice.provider.kimi.KimiDeviceIdentity
import splice.provider.kimi.KimiQuirks
import splice.provider.openai.ApiKeyAuthProvider
import splice.topology.TopologyLoader
import java.nio.file.Paths

/** Kimi /coding 403s an unrecognized UA; the Anthropic wire needs its version on every request. */
private val KIMI_BASE_HEADERS = mapOf(
    "anthropic-version" to "2023-06-01",
    "User-Agent" to "KimiCLI/1.5",
)
private val SSE_HEADERS = mapOf("Accept" to "text/event-stream")

internal class KimiPassthroughArm(
    private val statePaths: StatePaths,
    probeScope: CoroutineScope,
    log: LogSink,
    kimiRefresh: KimiRefresh = KimiRefresh(log),
) {
    // Kimi reads two answers of its own (its plan tier, its named 5-hour window) before the Anthropic standard.
    private val passthroughAssembly = PassthroughAssembly(HeadReplies.kimi)
    private val kimiOAuth = KimiOAuth(probeScope, log, kimiRefresh)

    internal fun kimiOauthProvider(ctx: ProviderBuild, label: String): Wired {
        val staticHeaders = PassthroughHeaders(KIMI_BASE_HEADERS).staticFor(ctx.providerCfg)
        val logins = kimiOAuth.kimiOauthAccounts(ctx, SSE_HEADERS + staticHeaders)
        val accounts = logins.map(KimiOAuthAccount::account)
        val default = WiredAccounts.providerAccount(accounts)
        val identity = logins.single { it.account === default }.identity
        val provider = passthroughAssembly.passthroughProviderFor(
            ctx = ctx,
            label = label,
            auth = default.auth,
            base = KimiQuirks().kimi(ctx.key),
            headers = PassthroughHeaders(KIMI_BASE_HEADERS, IdentityHeaders(identity::headers)),
        )
        return Wired(provider, default.auth, accounts)
    }

    internal fun kimiApiKeyProvider(ctx: ProviderBuild, label: String): Wired {
        val key = ctx.key
        val providerCfg = ctx.providerCfg
        val auth = ApiKeyAuthProvider(
            envVar = providerCfg.auth.effectiveApiKeyEnv(key),
            keyFile = providerCfg.auth.file?.let { Paths.get(TopologyLoader.expandHome(it)) },
        )
        val identity = KimiDeviceIdentity(deviceIdPath = statePaths.stateDir.resolve("$key-device_id"))
        return Wired(
            passthroughAssembly.passthroughProviderFor(
                ctx = ctx,
                label = label,
                auth = auth,
                base = KimiQuirks().kimi(key),
                headers = PassthroughHeaders(KIMI_BASE_HEADERS, IdentityHeaders(identity::headers)),
            ),
            auth,
        )
    }
}
