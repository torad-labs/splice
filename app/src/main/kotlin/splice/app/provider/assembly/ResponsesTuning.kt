package splice.app.provider.assembly

import splice.app.provider.ProviderBuild
import splice.core.auth.RefreshableAuthProvider
import splice.storage.config.StatePaths
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning

/** Responses providers that send the configured headers through their upstream locations. */
internal class ResponsesTuning(private val statePaths: StatePaths) {
    fun forHead(ctx: ProviderBuild, label: String, auth: RefreshableAuthProvider): ProviderTuning = ProviderTuning(
        name = ProviderName(key = ctx.key, label = label),
        catalog = ctx.catalog,
        pinnedModel = ctx.head.pinnedModel,
        auth = auth,
        locations = ProviderLocations(
            baseUrl = ctx.providerCfg.baseUrl,
            stateDir = statePaths.headsDir.resolve(ctx.key),
            headers = ctx.providerCfg.staticHeaders,
        ),
        watchdog = ctx.faultPlan.watchdog,
        loginCommand = ctx.faultPlan.loginCommand,
    )
}
