package splice.core.topology.catalog

import splice.core.model.ModelEntry
import splice.core.model.ModelTierSuffix
import splice.core.topology.ProviderConfig

/** A provider's declared rows as a pool reads them: a published id is decorated by the row whose id, with any tier
 *  suffix set aside, it spells, so the last row declared for each such id is the one a pool applies. */
internal class DeclaredPoolRows(provider: ProviderConfig) {
    val byModel: Map<String, ModelEntry> = provider.models.associateBy { ModelTierSuffix.strip(it.id) }

    /** Whether two declared rows differ only by a tier suffix (`m` and `m[1m]`), so a pool applies only one of them. */
    val folds: Boolean = byModel.size < provider.models.size
}
