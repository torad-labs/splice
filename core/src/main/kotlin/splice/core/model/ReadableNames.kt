package splice.core.model

/**
 * The selector assignments of one provider. A roster refresh extends these tables, never reassigns a
 * published name. Only IDs survive a refresh, not old catalogs. Membership is still the live roster:
 * a removed model is unavailable, not a reason to point its selector at another model.
 */
public class ReadableNames internal constructor(
    catalog: ModelCatalog,
    previous: ReadableNames? = null,
    published: Collection<String> = emptyList(),
    overrides: Map<String, String> = emptyMap(),
) {
    private val prefix = catalog.discoveryPrefix
    private val given = catalog.client.readable
    private val owners: MutableMap<String, String> = LinkedHashMap(previous?.owners.orEmpty())
    private val names: MutableMap<String, String> = LinkedHashMap(previous?.names.orEmpty())

    init {
        // On restart the published model IDs already tell us every ordinary name. A collision or
        // withdrawal is the only time the saved catalog needs to remember more than those IDs.
        if (overrides.isEmpty()) {
            extend(published.associateWith(::publishedNameOf))
        } else {
            val restored = LinkedHashMap<String, String>()
            published.forEach { id -> restored[id] = overrides[id] ?: publishedNameOf(id) }
            overrides.forEach { (id, name) -> restored.putIfAbsent(id, name) }
            // Claim every explicit/primary selector first so a disambiguated model cannot steal another's whole alias.
            restored.forEach { (id, name) ->
                names[id] = name
                owners[name] = id
            }
            restored.forEach { (id, name) -> claimWhole(id, name) }
        }
        // Only newcomers are sorted. Legacy catalogs assigned short names in publication order.
        val newcomers = catalog.models.map { ModelTierSuffix.strip(it.id) }.filterNot { it in names }.toSortedSet()
        extend(newcomers.associateWith(::fallbackNameOf))
    }

    private fun claimWhole(model: String, name: String) {
        val selector = prefix + model
        val whole = ClientModelNames.readable(selector, prefix, short = false)
        val ownsWhole = name == whole || (name == publishedNameOf(model) && !ClientModelNames.kept(selector))
        if (ownsWhole) owners.putIfAbsent(whole, model)
    }

    /** Only assignments the published roster alone cannot reconstruct, never a list of available models. */
    public fun overridesFor(published: Set<String>): Map<String, String> =
        names.filter { (id, name) -> id !in published || name != publishedNameOf(id) }

    /** Each model of [fresh] gets the name it is listed with, or the next free one. */
    private fun extend(fresh: Map<String, String>) {
        // Reserve a client's already usable selectors before shortening the other IDs in this batch.
        fresh.keys.forEach { id ->
            val raw = prefix + id
            if (ClientModelNames.kept(raw)) owners.putIfAbsent(raw, id)
        }
        fresh.forEach { (id, preferred) -> assign(id, preferred) }
    }

    private fun assign(model: String, preferred: String) {
        val selector = prefix + model
        val whole = ClientModelNames.readable(selector, prefix, short = false)
        // A newcomer can have *both* forms taken, including when its whole ID is another's short one.
        var name = if (owners[preferred] == null || owners[preferred] == model) preferred else whole
        var suffix = 2
        while (owners[name] != null && owners[name] != model) name = "$whole-${suffix++}"
        claim(model, name, whole)
    }

    private fun claim(model: String, name: String, whole: String) {
        names[model] = name
        owners[name] = model
        // Clients given a whole name before shortening still send it.
        owners.putIfAbsent(whole, model)
    }

    /** The ID Desktop keeps for [model], with its window hint. */
    public fun nameOf(model: String): String {
        val base = ModelTierSuffix.strip(model)
        val suffix = model.removePrefix(base)
        return (names[base] ?: fallbackNameOf(base)) + suffix
    }

    private fun fallbackNameOf(base: String): String =
        givenNameOf(base) ?: ClientModelNames.readable(prefix + base, prefix)

    /** The name a saved publication means for a model it lists no name for. */
    private fun publishedNameOf(base: String): String =
        givenNameOf(base) ?: ClientModelNames.readableInPublication(prefix + base, prefix)

    /** The name splice.toml gives a model whose selector Claude's clients drop, when it gives any. */
    private fun givenNameOf(base: String): String? =
        given?.takeUnless { ClientModelNames.kept(prefix + base) }?.let { it.prefix + it.nameOf(base) }

    /** The usual gateway selector unless it is already another model's published readable ID. */
    public fun selectorFor(model: String): String {
        val base = ModelTierSuffix.strip(model)
        val owner = owners[prefix + base]
        return if (owner != null && owner != base) nameOf(model) else prefix + model
    }

    /** The upstream model a readable name stands for, keeping its window hint. */
    public fun upstreamOf(id: String): String? {
        val base = ModelTierSuffix.strip(id)
        val model = owners[base] ?: return null
        return if (base == prefix + model) null else model + id.removePrefix(base)
    }

    /** The gateway selector a readable name stands for. */
    public fun selectorOf(id: String): String? = upstreamOf(id)?.let(::selectorFor)
}
