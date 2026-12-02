// NEW: V4-220 (2026-09-25) — what add-model offers and what it writes, moved out of AddModelVerb so the
// console's add-model decides exactly as `splice add-model` does: the same providers, the same remaining rows,
// the same edit and the same fail-closed parse. Only the picking differs (prompts, or a request). Nov 30, 2026
// (0.7.0): heads are not supported, so add-model offers each OpenRouter provider and writes its model rows; it no
// longer edits a head's `models = [...]` roster.
package splice.configuration.add

import splice.core.topology.ProviderFamilyRule
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.topology.TopologyLoader

private const val OPENROUTER = "openrouter"

/** One OpenRouter provider and the catalogue rows it does not declare yet ([remaining]). */
internal data class AddModelOffer(
    val providerKey: String,
    val remaining: List<AddModel>,
)

/** The rows picked from one [offer], in the catalogue's order. */
internal data class AddModelPlan(val offer: AddModelOffer, val models: List<AddModel>)

internal class AddModelOffers {

    /** Every provider of the OpenRouter family, in splice.toml's order: `[providers.openrouter]`, and one a second
     *  `splice add openrouter --name NAME` wrote beside it. */
    fun of(topology: Topology): List<AddModelOffer> {
        val profile = AddProfiles().find(OPENROUTER) ?: return emptyList()
        val family = ProviderFamilyRule()
        return topology.providers.filter { (key, provider) -> family.of(key, provider) == OPENROUTER }
            .map { (key, provider) ->
                val declared = provider.models.map { it.id }.toSet()
                AddModelOffer(key, profile.models.filter { it.id !in declared })
            }
    }
}

/** What composing an add-model came to: the file's new text, or the sentence that says why there is none. */
internal sealed class AddModelComposed {
    class Edited(val text: String) : AddModelComposed()

    class Refused(val sentence: String) : AddModelComposed()
}

/** [plan] composed into the config text: its rows appended under the provider, then parsed. */
internal class AddModelCompose {

    operator fun invoke(existing: String, plan: AddModelPlan): AddModelComposed {
        val key = plan.offer.providerKey
        val rows = plan.models.flatMap { model ->
            listOf(
                "[[providers.$key.models]]",
                "id = \"${model.id}\"",
                "label = \"${model.label}\"",
                "context_window = ${model.contextWindow}",
            ) + model.ratesLine()
        }
        val extra = if (rows.isEmpty()) "\n" else rows.joinToString("\n", prefix = "\n", postfix = "\n")
        return unparseableOr(existing.trimEnd('\n') + extra)
    }

    /** FAIL CLOSED (review 2026-09-17 (2)): the composition is parsed by the loader `splice` itself
     *  boots with BEFORE any byte reaches the operator's file, so a composition that does not load refuses instead
     *  of riding ATOMIC_MOVE over a working splice.toml. Nothing is written on the refusal — not
     *  even the temp file, which is created after this returns. */
    private fun unparseableOr(composed: String): AddModelComposed {
        val failure = Cancellables.runCatchingCancellable { TopologyLoader.parse(composed) }.exceptionOrNull()
            ?: return AddModelComposed.Edited(composed)
        return AddModelComposed.Refused(
            "the models do not parse with splice.toml, so it was left untouched: " + SafeFailureText.render(failure),
        )
    }
}
