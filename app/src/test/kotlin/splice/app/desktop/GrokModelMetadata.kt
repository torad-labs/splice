package splice.app.desktop

import splice.core.model.DiscoveredModel
import splice.core.model.ModelListing
import splice.core.model.ModelRuntimeMetadata

/** Example listing data only. A refreshed roster must not retain a description absent from the new response.
 *  Source: https://docs.x.ai/developers/models */
internal object GrokModelMetadata {
    internal const val GROK_HOST: String = "api.x.ai"
    internal val models: Map<String, DiscoveredModel> = listOf(
        model("grok-4.7", "", "Grok for coding, agentic tasks and knowledge work."),
        model("grok-4.6", "", "Grok 4.6 for coding and reasoning tasks."),
        model("grok-build-latest", "", "Grok Build for software engineering and agent workflows."),
        model("grok-4.3", "", "Grok 4.3 for tool use and instruction following."),
        model("grok-4.20-0309-non-reasoning", "Grok 4.20 Non-Reasoning", "Grok 4.20 without reasoning."),
        model("grok-4.20-0309-reasoning", "Grok 4.20 Reasoning", "Grok 4.20 with reasoning."),
        model("grok-4.20-multi-agent-0309", "Grok 4.20 Multi-Agent", "Grok's multi-agent research model."),
    ).associateBy { it.id }

    private fun model(id: String, label: String, description: String): DiscoveredModel =
        DiscoveredModel(id, label, runtimeMetadata = ModelRuntimeMetadata(listing = ModelListing(description)))
}
