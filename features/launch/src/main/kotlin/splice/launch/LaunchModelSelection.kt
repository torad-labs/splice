package splice.launch

import splice.core.model.ModelCatalog

/** One default for a launch and the surfaces that act before a session has named a model. */
public object LaunchModelSelection {
    public const val PINNED_MODEL_UNAVAILABLE: String = "no live published model is available for pinned_model"

    /** Read from one current, filtered [catalog]; null means a required published pin is unavailable.
     *  A literal or client-owned default keeps its boot spelling, including an intentionally empty one. */
    public fun pinned(boot: String, catalog: ModelCatalog?): String? = when {
        catalog == null -> boot
        catalog.client.firstModel?.pin == true || catalog.client.publishedOnly ->
            catalog.pinnedModel.takeIf(String::isNotBlank)
        else -> boot
    }
}
