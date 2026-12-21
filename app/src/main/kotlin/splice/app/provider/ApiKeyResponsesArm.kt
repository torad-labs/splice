package splice.app.provider

import splice.app.provider.assembly.ResponsesTuning
import splice.auth.Wired
import splice.core.topology.ApiKeyProviderRegistry
import splice.core.topology.ApiKeyResponsesProfile
import splice.provider.grok.GrokProvider
import splice.provider.grok.GrokQuirks
import splice.provider.openai.OpenAiQuirks
import splice.provider.openai.OpenAiResponsesProvider
import splice.storage.config.StatePaths

/** [statePaths] names each head's own directory (V4-334: its reasoning outlives a restart). */
internal class ApiKeyResponsesArm(statePaths: StatePaths) {
    private val tuning = ResponsesTuning(statePaths)
    private val quirksOverlay = QuirksOverlay()

    internal fun apiKeyResponsesProvider(ctx: ProviderBuild, label: String): Wired {
        val head = ctx.head
        val providerCfg = ctx.providerCfg
        val profile = ApiKeyProviderRegistry.responsesProfile(head.provider, providerCfg.quirks)
        val auth = KeyAuth().of(ctx)
        val settings = tuning.forHead(ctx, label, auth)
        val reasoning = ReasoningWiring.settingsOf(ctx.cfg)
        val provider = when (profile) {
            ApiKeyResponsesProfile.XAI -> GrokProvider(
                settings,
                reasoning,
                quirksOverlay.responsesQuirks(providerCfg, GrokQuirks().defaultQuirks(), ctx.cfg),
            )
            ApiKeyResponsesProfile.OPENAI -> OpenAiResponsesProvider(
                settings,
                reasoning,
                quirksOverlay.responsesQuirks(providerCfg, OpenAiQuirks().defaultQuirks(), ctx.cfg),
            )
        }
        return Wired(provider, auth)
    }
}
