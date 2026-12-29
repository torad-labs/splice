package splice.mods.handover

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import splice.mods.events.ModTurnEvents
import splice.mods.run.ModEvent
import splice.mods.sessions.ModSessionEntry

public const val MOD_HANDOVER_PATH: String = "/api/mods/handover"
internal const val MOD_HANDOVER_CAPACITY: Int = 4096 // why: bound the backlog while the successor opens its listener

// why: amortize local HTTP without holding the entire backlog in a body
internal const val MOD_HANDOVER_BATCH_SIZE: Int = 64
internal const val MOD_HANDOVER_DROPPED: String = "handoverDropped"

// why: a retired daemon keeps retrying for up to 15 minutes, so a receipt outlives that by a margin and is never
// dropped for being the seventeenth sender
internal const val MOD_HANDOVER_RECEIPT_MS: Long = 20L * 60 * 1000

// why: only a runaway list could reach this; age, not count, is what ends a receipt
internal const val MOD_HANDOVER_RECEIPT_CAP: Int = 4096

@Serializable
public data class ModHandoverBatch(
    public val events: List<ModDelivery>,
    public val dropped: Long = 0,
    public val sender: String? = null,
    public val ordinal: Long = 0,
    public val starts: List<ModSessionEntry> = emptyList(),
    public val startsComplete: Boolean = false,
    public val uncertain: ModHandoverReceipt? = null,
    /** The last batch the sending daemon accepted from each earlier sender, so a retry of one is not told twice. */
    public val accepted: Map<String, Long> = emptyMap(),
    /** Monotonic elapsed milliseconds since acceptance, measured by the sender at the time of transfer. */
    public val acceptedAgeMs: Map<String, Long> = emptyMap(),
) {
    public fun valid(): Boolean = bounded() && events.all { it.event.name in ModHandoverEvents.names }

    /** A lost receipt for a batch we already accepted is not a lost delivery. */
    internal fun droppedAfter(last: Long): Long {
        val confirmed = uncertain?.takeIf { it.ordinal <= last }?.count ?: 0
        return (dropped - confirmed).coerceAtLeast(0)
    }

    private fun bounded(): Boolean =
        events.size + starts.size <= MOD_HANDOVER_BATCH_SIZE && (dropped >= 0 && ordinal >= 0) &&
            accepted.size <= MOD_HANDOVER_RECEIPT_CAP && accepted.keys == acceptedAgeMs.keys &&
            acceptedAgeMs.values.all { it >= 0 } && uncertain?.bounded() != false
}

@Serializable
public data class ModHandoverReceipt(public val ordinal: Long, public val count: Int) {
    /** Whether one batch could have had this receipt. */
    internal fun bounded(): Boolean = ordinal >= 0 && count in 0..MOD_HANDOVER_BATCH_SIZE
}

@Serializable
public data class ModDelivery(
    public val event: ModEvent,
    public val offAll: Boolean = false,
    public val offNames: Set<String> = emptySet(),
    public val only: String? = null,
    @Transient val received: Boolean = false,
) {
    public fun sealed(): ModDelivery? {
        val options = event.audience?.options()
        if (options?.all == true || only?.let { options?.suppresses(it) } == true) return null
        val sealed = event.sealed() ?: return null
        return if (options == null && sealed === event) {
            this
        } else {
            copy(event = sealed, offNames = offNames + options?.names.orEmpty())
        }
    }
}

internal object ModHandoverEvents {
    public val names = ModTurnEvents.names + setOf("session.start", "session.end")
}
