// PORT-OF: PassthroughStreamTranslator.kt @ 71a203c — invariants unchanged: CX-18's usage alias
// reads, on their own type with the four buckets they fill and the disjoint-usage projection that
// reads them back, moved verbatim.
package splice.dialect.anthropic

import kotlinx.serialization.json.JsonObject
import splice.core.turn.CacheWrite
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.turn.UsageMeasure
import splice.core.turn.UsageOrigin
import splice.core.util.JsonScalars

/** The passthrough dialect's usage accounting: the four Anthropic token buckets, the CX-18 alias
 *  reads that fill them, and the disjoint-usage projection the outcome carries. */
internal class PassthroughUsage {

    private var inputTokens = 0L
    private var cacheRead = 0L
    private var cacheCreation = 0L
    private var cacheCreationHourly = 0L
    private var outputTokens = 0L
    private val reported = mutableSetOf<UsageField>()
    private val measured = mutableSetOf<UsageMeasure>()

    /** Anthropic usage is disjoint; re-add the cache buckets so HeadServer's cached-subtraction
     *  reproduces the correct disjoint numbers. cachedTokens carries the prompt-cache-read hit.
     *
     *  V4-85: cacheWriteTokens carries the cache-WRITE half back out again. It used to be folded
     *  into inputTokens and then dropped, which left a cache write indistinguishable from a cache
     *  MISS downstream — so it billed at the input rate and the declared cache_write rate was dead
     *  arithmetic. inputTokens stays INCLUSIVE of it (CX-18: the context-window percentage is
     *  `(input + cache_creation + cache_read) / window`, which this numerator has to keep feeding);
     *  the new field is a disjoint READ-OFF of that same total, not an addition to it. */
    internal fun toUsage(): Usage = Usage(
        inputTokens = inputTokens + cacheRead + cacheCreation,
        outputTokens = outputTokens,
        cachedTokens = cacheRead,
        cacheWrite = CacheWrite(cacheCreation, cacheCreationHourly),
        reported = reported.toSet(),
        origin = UsageOrigin(measured = inclusiveMeasured()),
    )

    /** The backend's disjoint counts, before the outcome's inclusive input normalization. The 1-hour
     *  write appears only on a turn that wrote one, so the usual line is unchanged and the TTL split is
     *  readable on exactly the turns whose price depends on it. */
    internal fun describe(): String =
        "input_tokens=$inputTokens cache_read_input_tokens=$cacheRead " +
            "cache_creation_input_tokens=$cacheCreation " +
            (if (cacheCreationHourly > 0) "ephemeral_1h_input_tokens=$cacheCreationHourly " else "") +
            "output_tokens=$outputTokens"

    internal fun harvestUsage(u: JsonObject?) {
        u ?: return
        JsonScalars.firstLong(u, "input_tokens")?.let {
            inputTokens = it
            reported += setOf(UsageField.INPUT, UsageField.CACHED, UsageField.CACHE_WRITE)
            measured += UsageMeasure.INPUT
        }
        JsonScalars.firstLong(u, "cache_read_input_tokens")?.let {
            cacheRead = it
            reported += UsageField.CACHED
            measured += UsageMeasure.CACHE_READ
        }
        cacheCreationTokens(u)?.let { harvestCacheWrite(u, it) }
        JsonScalars.firstLong(u, "output_tokens")?.let {
            outputTokens = it
            reported += UsageField.OUTPUT
            measured += UsageMeasure.OUTPUT
        }
    }

    /** One usage object's cache write of [total] tokens, and the share of it held for an hour.
     *
     *  Nov 17, 2026: Anthropic's message_delta repeats the write's total with no breakdown of its own (the breakdown
     *  is in message_start, and again under `iterations`). Reading that as "no hourly share" put every 1-hour write
     *  of a streamed turn back at the five-minute rate, and no perf row carried the hourly count. The split an
     *  earlier usage object gave for the same total still describes it, so it is kept. */
    private fun harvestCacheWrite(u: JsonObject, total: Long) {
        val breakdown = u["cache_creation"] as? JsonObject
        val repeated = breakdown == null && total == cacheCreation && UsageMeasure.CACHE_WRITE in measured
        cacheCreation = total
        reported += UsageField.CACHE_WRITE
        measured += UsageMeasure.CACHE_WRITE
        if (repeated) return
        // Oct 10, 2026 review: the 1-hour TTL share is named explicitly (never matched by suffix, since future TTLs
        // must earn their own rate column), read once from the nested breakdown for both clamping and provenance.
        val hourly = JsonScalars.firstLong(breakdown, HOURLY_WRITE_KEY)
        cacheCreationHourly = (hourly ?: 0L).coerceAtMost(total)
        measured -= UsageMeasure.CACHE_WRITE_1H
        if (hourly != null && hourly in 0L..total) measured += UsageMeasure.CACHE_WRITE_1H
    }

    private fun inclusiveMeasured(): Set<UsageMeasure> = if (
        measured.containsAll(setOf(UsageMeasure.CACHE_READ, UsageMeasure.CACHE_WRITE))
    ) {
        measured.toSet()
    } else {
        measured - UsageMeasure.INPUT
    }

    /** CX-18: the flat total, else the sum of Anthropic's newer per-TTL `cache_creation` buckets.
     *  Flat wins so a backend sending both is not double-counted, and the sum (not a first-of read)
     *  is what the two TTL buckets mean. These tokens fold into inputTokens in [toUsage], so
     *  missing them understated the whole context-window percentage on cache-writing turns. */
    private fun cacheCreationTokens(u: JsonObject): Long? =
        JsonScalars.firstLong(u, "cache_creation_input_tokens")
            ?: (u["cache_creation"] as? JsonObject)?.let(::bucketSum)

    /** SCOPED to *_input_tokens, not every value in the object. Summing everything picks up a future non-additive
     *  sibling — a `total`, a `ttl` in seconds — and folds it into inputTokens and therefore used_percentage, i.e.
     *  premature auto-compaction: the same class CX-18 exists to prevent, in the other direction. Naming the two
     *  known TTL keys instead would miss a new ephemeral_1d_input_tokens bucket, so the suffix is the right seam.
     *
     *  Null, which leaves the write unmeasured, when no bucket reports, when one is not a whole number of tokens, or
     *  when the sum is past the largest count: a guess here would be billed and shown as a measurement. */
    private fun bucketSum(nested: JsonObject): Long? {
        val counts = nested.filterKeys { it.endsWith("_input_tokens") }.values.mapNotNull { JsonScalars.str(it) }
        if (counts.isEmpty()) return null
        return counts.fold(0L) { sum, count ->
            val tokens = count.toLongOrNull()
            if (tokens == null || tokens !in 0L..Long.MAX_VALUE - sum) return null
            sum + tokens
        }
    }
}

// why: Anthropic's own name for the 1-hour cache-creation bucket, the one TTL splice carries a price for.
private const val HOURLY_WRITE_KEY = "ephemeral_1h_input_tokens"
