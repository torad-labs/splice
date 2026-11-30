// NEW: usage-gateway-turns (Nov 30, 2026). The books a turn is written into, as the control plane's usage readers read
// them. Every turn runs through the gateway now, on its provider's runtime, and is booked under the provider's books key
// (BooksKeys). Heads are not supported any more, yet the usage, perf, economics and live-turn readers listed only the
// heads, so they answered zero for every turn the gateway served, and nothing at all for a provider with no head. They
// read these instead: one row per provider, keyed by its books key, whether or not a head of any name is left in
// splice.toml.
package splice.app.control

import splice.accounts.pool.HeadAccountPoolSource
import splice.core.model.ModelCatalog
import splice.head.ProviderRuntime

/** One provider's books, read under [key], the key they are kept under: the provider's own, or `providers.<provider>`
 *  when a head named like it serves another provider. [provider] is the provider's key in splice.toml, which every row
 *  read from these books carries as `provider`. */
internal data class GatewayBooks(
    val provider: String,
    val key: String,
    val sources: HeadSources,
    val usageWarning: UsageWarningSource,
    val billing: GatewayBilling,
    /** The runtime the provider's turns run through: its refusal (V4-398) and its inflight gate, read when asked. */
    val runtime: ProviderRuntime? = null,
    /** The provider's account pool as a read, null where it keeps none. */
    val accounts: HeadAccountPoolSource? = null,
)

/** How the provider is paid for: [authKind] as splice.toml spells it and its [family] (ProviderFamilyRule; `local` runs
 *  on this machine), which the readers' unpriced-turn reason reads, and the [catalog] whose rate card prices its turns. */
internal data class GatewayBilling(val authKind: String?, val family: String?, val catalog: ModelCatalog? = null)

/** The gateway's books of every provider it serves, read at call time: the providers serve only once the door opens,
 *  after the control plane is built. */
internal fun interface GatewayBooksSource {
    operator fun invoke(): List<GatewayBooks>
}
