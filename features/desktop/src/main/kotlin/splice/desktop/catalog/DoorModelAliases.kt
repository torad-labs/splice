package splice.desktop.catalog

import splice.core.model.ClientModelNames
import splice.core.model.ModelTierSuffix

/** Computes the deduplicated alias list for each served model on `/v1/models`, so clients and `seatd-pipe` resolve
 *  every legacy prefix, un-shortened readable name, and raw backend model id to the row's one canonical `id`. */
internal class DoorModelAliases(
    private val lineup: DesktopLineup,
    all: List<ServedModel>,
) {
    private val canonicalIds: Set<String> = all.mapTo(HashSet()) { it.desktopId }
    private val primaryRawOwner: Map<String, String> = buildMap {
        all.forEach { model ->
            val base = ModelTierSuffix.strip(model.fact.id)
            putIfAbsent(base, model.desktopId)
        }
    }

    public fun of(model: ServedModel): List<String> {
        val id = model.desktopId
        val base = ModelTierSuffix.strip(model.fact.id)
        val rawSelector = model.provider.catalog.wrap(base)
        val prefix = model.provider.catalog.discoveryPrefix
        val wholeReadable = ClientModelNames.readable(prefix + base, prefix, short = false)
        val candidates = buildList {
            add(rawSelector)
            lineup.aliases.prefixesFor(model.provider.key).forEach { add(it + base) }
            model.claude?.takeUnless { model.provider.joined }?.let { claude ->
                add("claude--$claude")
                add("claude-anthropic--$claude")
                add("claude-claude--$claude")
            }
            add(wholeReadable)
            model.rows.forEach { add(ModelTierSuffix.strip(it.model)) }
            if (primaryRawOwner[base] == id) add(base)
        }
        return candidates
            .filter { it.isNotBlank() && it != id && it !in canonicalIds }
            .filter { alias -> model.provider.catalog.names.upstreamOf(alias)?.let { it == base } != false }
            .distinct()
    }
}
