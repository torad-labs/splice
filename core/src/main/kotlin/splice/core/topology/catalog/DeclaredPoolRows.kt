package splice.core.topology.catalog

import splice.core.model.ModelEntry
import splice.core.model.ModelTierSuffix
import splice.core.topology.ProviderConfig

/** A provider's declared rows as a pool reads them: a published id is decorated by the row whose id, with any tier
 *  suffix set aside, it spells, so the last row declared for each such id is the one a pool applies. */
internal class DeclaredPoolRows(provider: ProviderConfig) {
    val byModel: Map<String, ModelEntry> = provider.models.associateBy { ModelTierSuffix.strip(it.id) }

    /** The rows a later row naming the same model replaces (`m` before `m[1m]`): a pool applies none of them. */
    val replaced: List<ModelEntry> = provider.models.filter { byModel[ModelTierSuffix.strip(it.id)] !== it }
}
