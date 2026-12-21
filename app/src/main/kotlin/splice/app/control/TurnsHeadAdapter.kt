// NEW: LAYOUT-01 — control-owned adapters from ManagedHead into the turns feature's projection, so the
// compaction and capture routes read their head facts without importing ManagedHead.
package splice.app.control

import splice.app.control.api.HeadResolver
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.head.TurnsHeads

internal object TurnsHeadAdapter {
    fun heads(heads: Map<String, ManagedHead>): TurnsHeads = TurnsHeads { heads.values.map { adapt(it, it.head.key) } }

    /** The shared by-name lookup (key first, then every wrapper-command match). */
    fun lookup(resolver: HeadResolver): TurnsHeadLookup =
        TurnsHeadLookup { name -> resolver.headByName(name).map { adapt(it, resolver.configLayer(it)) } }

    fun wires(resolver: HeadResolver): TurnsHeadLookup = TurnsHeadLookup { name ->
        listOfNotNull(resolver.wireTarget(name)?.let { adapt(it, resolver.configLayer(it)) })
    }

    /** Only trace and capture routes may address a provider's separate trace, never a listener operation. */
    fun traces(resolver: HeadResolver, ports: ObservationPorts): TurnsHeadLookup {
        val ordinary = lookup(resolver)
        return TurnsHeadLookup { name ->
            ports.turns.providerTraces[name]?.let(::listOf) ?: ordinary.byName(name)
        }
    }

    /** Kept-trace counts and purges target the route's own active store, including a detached provider store
     *  after its same-key legacy listener has been removed. */
    fun traceStores(resolver: HeadResolver, ports: ObservationPorts): TurnsHeadLookup {
        val ordinary = lookup(resolver)
        return TurnsHeadLookup { name ->
            val stores = ports.turns.providerTraces
            val key = name.removePrefix("heads.")
            if (key != name) {
                ordinary.byName(key).filter { it.key == key && it.configKey != key && it.configKey in stores }
                    .map { it.copy(trace = null, configKey = key) }
            } else {
                stores[name]?.let(::listOf) ?: ordinary.byName(name).map { stores[it.configKey] ?: it }
            }
        }
    }

    /** The live turns' lookup: a provider by the key its books are kept under, since every turn runs through the gateway
     *  on its provider's runtime, which holds that key's live turns (GatewayBooks, usage-gateway-turns). */
    fun providerLookup(books: GatewayBooksSource): TurnsHeadLookup =
        TurnsHeadLookup { name -> books().filter { it.key == name }.map(::adapt) }

    private fun adapt(head: ManagedHead, configKey: String): TurnsHead =
        TurnsHead(
            key = head.head.key,
            compact = head.sources.compact,
            catalog = head.statusline.catalog,
            trace = head.sources.trace,
            configKey = configKey,
        )

    private fun adapt(books: GatewayBooks): TurnsHead =
        TurnsHead(
            key = books.key,
            compact = books.sources.compact,
            catalog = books.billing.catalog,
            trace = books.sources.trace,
        )
}
