package splice.core.head

import splice.core.model.ClientModelNames
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.catalog.FIRST_PUBLISHED_MODEL
import splice.core.topology.gateway.GatewaySelectorPrefixes

/** The selector an offline command can suggest without knowing the head's published models. */
public object ConfiguredHeadSelector {
    public fun of(head: HeadConfig): String? =
        head.pinnedModel.takeUnless { it.isBlank() || it == FIRST_PUBLISHED_MODEL }?.let { model ->
            head.claude.readable?.takeIf { it.prefix.isNotEmpty() }?.given(head.discoveryPrefix, model)
                ?: ClientModelNames.readable(head.discoveryPrefix + model, head.discoveryPrefix)
        }

    /** The gateway's selector for the provider keyed [key], as `/model` names it: its pinned model, else the first
     *  model it declares; null when it names neither. */
    public fun forProvider(key: String, provider: ProviderConfig): String? {
        val pinned = provider.pinnedModel?.takeUnless { it.isBlank() || it == FIRST_PUBLISHED_MODEL }
        return (pinned ?: provider.models.firstOrNull()?.id)?.let { GatewaySelectorPrefixes.canonical(key) + it }
    }
}
