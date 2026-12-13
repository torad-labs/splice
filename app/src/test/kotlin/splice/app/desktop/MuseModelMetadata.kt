package splice.app.desktop

import splice.core.model.DiscoveredModel
import splice.core.model.ModelListing
import splice.core.model.ModelRuntimeMetadata

/** Example listing data only. A refreshed roster must not retain a description absent from the new response.
 *  Source: https://dev.meta.ai/docs/models and https://dev.meta.ai/docs/choose-a-model */
internal object MuseModelMetadata {
    internal const val MUSE_HOST: String = "api.meta.ai"
    internal val models: Map<String, DiscoveredModel> = listOf(
        model(
            "muse-wonder-full-1.0",
            "Muse Wonder Full 1.0",
            "High-capability model for complex coding and agent work.",
            MUSE_ALL,
            "max",
        ),
        model(
            "muse-wonder-full-1.0-contributor",
            "Muse Wonder Full 1.0 Contributor",
            CONTRIBUTOR_DESCRIPTION,
            MUSE_ALL,
            "max",
        ),
        model(
            "muse-wonder-1.0",
            "Muse Wonder 1.0",
            "For complex software engineering and long-running agents.",
            MUSE_ALL,
            "max",
        ),
        model("muse-wonder-1.0-contributor", "Muse Wonder 1.0 Contributor", CONTRIBUTOR_DESCRIPTION, MUSE_ALL, "max"),
        model("muse-spark-1.3", "Muse Spark 1.3", "Agentic and coding work at scale.", MUSE_ALL, "high"),
        model("muse-spark-1.2", "Muse Spark 1.2", "Agentic and coding work at scale.", MUSE_SPARK, "high"),
        model(
            "muse-spark-1.1",
            "Muse Spark 1.1",
            "Original Muse Spark model for coding and agentic work.",
            MUSE_SPARK,
            "high",
        ),
        model("muse-spark-1.3-contributor", "Muse Spark 1.3 Contributor", CONTRIBUTOR_DESCRIPTION, MUSE_SPARK, "high"),
        model("muse-spark-1.2-contributor", "Muse Spark 1.2 Contributor", CONTRIBUTOR_DESCRIPTION, MUSE_SPARK, "high"),
        model("muse-ember-1.0", "Muse Ember 1.0", "Efficient model for high-volume, repeated tasks.", MUSE_ALL, "max"),
        model("assetgen-nano-1.0", "AssetGen Nano 1.0", "Meta lists this model without capability details."),
        model("assetgen-pro-1.0", "AssetGen Pro 1.0", "Meta lists this model without capability details."),
    ).associateBy { it.id }

    private fun model(
        id: String,
        label: String,
        description: String,
        efforts: List<String> = emptyList(),
        defaultEffort: String? = null,
    ): DiscoveredModel {
        val listing = ModelListing(description, efforts, defaultEffort)
        return DiscoveredModel(id, label, runtimeMetadata = ModelRuntimeMetadata(listing = listing))
    }
}

private const val CONTRIBUTOR_DESCRIPTION = "Contributor mode: content may be used to train Meta models."
private val MUSE_SPARK = listOf("minimal", "low", "medium", "high", "xhigh")
private val MUSE_ALL = MUSE_SPARK + "max"
