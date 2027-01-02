// NEW: what the models of a joined gateway are called on this one. Each keeps the selector its own gateway lists it by,
// so a model is named alike on both machines. Where a provider here already answers to that selector the local one keeps
// it, and the joined gateway's model is listed as `<selector>@<gateway>`. Settled over the whole lineup at each read, so
// a local sign-in that brings the same model takes the plain name from then on.
package splice.desktop.catalog

import splice.client.models.AnthropicTiers
import splice.core.model.ModelTierSuffix
import splice.desktop.DoorProvider

internal class JoinedNames(private val all: DesktopLineup) {
    private val tiers = AnthropicTiers()

    /** [all] with each joined gateway's models under the names they are listed by; an earlier gateway wins over a later
     *  one, as a local provider wins over both. */
    fun settled(): DesktopLineup {
        val joined = all.providers.filter { it.joined }
        val kept = joined.mapTo(HashSet()) { it.key }
        val own = all.copy(
            providers = all.providers.filterNot { it.joined },
            models = all.models.filterNot { it.provider in kept },
        )
        return joined.fold(own) { before, gateway ->
            before.copy(providers = before.providers + gateway, models = before.models + named(gateway, before))
        }
    }

    private fun named(gateway: DoorProvider, before: DesktopLineup): List<DoorModel> =
        all.models.filter { it.provider == gateway.key }.map { row ->
            val taken = before.findInDesktop(row.upstream) != null || away(before, row.upstream)
            val listed = if (taken) "${row.upstream}@${gateway.key}" else row.upstream
            // A Claude model's bare id is routed by tier (DoorRouting), as a local provider's is, so its row keeps the
            // gateway's own prefix and only the list shows the bare id.
            val bare = !taken && tiers.modelOf(ModelTierSuffix.strip(row.upstream)) != null
            row.copy(model = if (bare) row.model else listed, listedAs = listed)
        }

    /** Whether a local provider that is signed out published [selector]: its names stay its own while it is away. */
    private fun away(before: DesktopLineup, selector: String): Boolean =
        before.leftOut.filterNot { it.served.joined }.any { out ->
            val names = out.served.catalog.names
            names.upstreamOf(selector) != null ||
                out.served.catalog.live().models.any { names.selectorFor(it.id) == selector }
        }
}
