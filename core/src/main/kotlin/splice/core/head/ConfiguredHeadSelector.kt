package splice.core.head

import splice.core.topology.HeadConfig
import splice.core.topology.catalog.FIRST_PUBLISHED_MODEL

/** The selector an offline command can suggest without knowing the head's published models. */
public object ConfiguredHeadSelector {
    public fun of(head: HeadConfig): String? =
        head.pinnedModel.takeUnless { it.isBlank() || it == FIRST_PUBLISHED_MODEL }
            ?.let { head.discoveryPrefix + it }
}
