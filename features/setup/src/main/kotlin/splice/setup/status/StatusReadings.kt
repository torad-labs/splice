// NEW: Nov 21, 2026 — split from StatusTable.kt along its seam: what the daemon's /health reports beyond the table's
// rows is read here, and the table only draws it. Nov 30, 2026: the rows are the gateway's providers, so a provider's
// word gathers the readings of every key the daemon names it by (its own and its books').
package splice.setup.status

import splice.core.head.HeldTurnReading
import splice.core.usage.QuotaFull

/** What status learns beyond the lineup: from the daemon's /health, keyed as the daemon keeps its books, the instant a
 *  quota refusal lifts, a spent plan window, the turns held and a provider refusing every turn; and, by provider key,
 *  the endpoint of a local runtime that does not answer. */
internal class StatusReadings(
    private val quotaResetAtEpochSeconds: Map<String, Long> = emptyMap(),
    private val runtimeNotAnswering: Map<String, String> = emptyMap(),
    private val quotaFull: Map<String, QuotaFull> = emptyMap(),
    private val held: Map<String, List<HeldTurnReading>> = emptyMap(),
    /** 2026-11-09 audit: each provider refusing every request, and why it refused the last. */
    private val refusing: Map<String, String> = emptyMap(),
) {
    /** One provider's word over every key in [keys]: the first reading any of them carries, and all their held turns. */
    public fun wordFor(keys: Collection<String>): ProviderWord =
        ProviderWord(
            keys.firstNotNullOfOrNull(quotaResetAtEpochSeconds::get),
            keys.firstNotNullOfOrNull(runtimeNotAnswering::get),
            keys.firstNotNullOfOrNull(quotaFull::get),
            keys.flatMap { held[it].orEmpty() },
            keys.firstNotNullOfOrNull(refusing::get),
        )
}

/** What status learned about one provider beyond the lineup: the instant it stops refusing turns, epoch seconds
 *  (V4-398), the endpoint of its local runtime when that does not answer (V4-415), and its reading when it names a
 *  window fully used (V4-452). All null for one that is fine. */
internal data class ProviderWord(
    public val quotaResetAtEpochSeconds: Long?,
    public val runtimeEndpoint: String? = null,
    public val quotaFull: QuotaFull? = null,
    /** Failure-handling slice 5: the turns the provider holds until their cause lifts, oldest first. */
    public val held: List<HeldTurnReading> = emptyList(),
    /** 2026-11-09 audit: why a provider refusing every request refused the last one, null while it admits turns. */
    public val refusing: String? = null,
)
