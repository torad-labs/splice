package splice.core.head

import splice.core.topology.FIRST_PUBLISHED_MODEL
import splice.core.topology.HeadConfig

/** The selector an offline command can suggest without knowing the head's published models. */
public object ConfiguredHeadSelector {
    public fun of(head: HeadConfig): String? =
        head.pinnedModel.takeUnless { it.isBlank() || it == FIRST_PUBLISHED_MODEL }
            ?.let { head.discoveryPrefix + it }
}
