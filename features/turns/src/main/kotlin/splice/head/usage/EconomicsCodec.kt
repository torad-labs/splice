// Wave 6: the economics file's shape, read and written, split out of EconomicsStore so the store
// keeps room under detekt's per-class function ceiling for its own behaviour.
package splice.head.usage

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The file's shape, read and written. */
internal class EconomicsCodec {
    /** One hour as the file holds it: the writing side of [bucketFrom]. */
    fun encode(b: EconomicsBucket): JsonObject = buildJsonObject {
        put("hour", b.hour)
        put("turns", b.turns)
        put("local_steps", b.localSteps)
        put("unreported_usage_turns", b.counts.unreportedUsageTurns)
        put("in_tokens", b.inTokens)
        put("cached_tokens", b.cachedTokens)
        put("cache_write_tokens", b.cacheWriteTokens)
        put("out_tokens", b.outTokens)
        put("req_bytes", b.reqBytes)
        put("upstream_req_bytes", b.upstreamBytes)
        put("tools_eager", b.toolsEager)
        put("tools_deferred", b.toolsDeferred)
        put("deferral_turns", b.deferralTurns)
        put("rate_limited", b.rateLimited)
        put("cost_usd", b.costUsd) // null writes JSON null: "not priced then"
        put("unpriced_turns", b.unpricedTurns)
        put("failed_turns", b.cost.failedTurns) // null writes JSON null: not counted then
        put("plan_turns", b.cost.planTurns) // null writes JSON null: never split
        put("plan_value_usd", b.cost.planValueUsd)
        put("plan_unpriced_turns", b.cost.planUnpricedTurns)
    }

    /** One numeric field, or null when absent or unparseable. A MEMBER taking the object as its
     *  first parameter rather than the extension the original wrote: the receiver is kotlinx's,
     *  so the compliant spelling puts it in the signature (kt-no-extension-functions). */
    fun long(o: JsonObject, key: String): Long? = (o[key] as? JsonPrimitive)?.content?.toLongOrNull()

    /** An absent or garbage numeric field reads as 0 rather than dropping the whole hour: a
     *  partially-written row should still contribute the counters it does carry. `hour` is the
     *  one exception: without it the row cannot be placed, so [bucketFrom] returns null. */
    fun longOr(o: JsonObject, key: String): Long = long(o, key) ?: 0L

    fun bucketFrom(o: JsonObject): EconomicsBucket? {
        val hour = long(o, "hour") ?: return null
        return EconomicsBucket(
            hour = hour,
            counts = EconomicsTurnCounts(
                longOr(o, "turns"),
                longOr(o, "local_steps"),
                longOr(o, "unreported_usage_turns"),
            ),
            tokens = BucketTokens(
                inTokens = longOr(o, "in_tokens"),
                cachedTokens = longOr(o, "cached_tokens"),
                // THE MIGRATION, and it is deliberately the absent-field default rather than a version
                // stamp: every economics.json written before V4-86 carries no `cache_write_tokens` key,
                // and [longOr] reads an absent key as 0, which is the TRUE historical value, because
                // no cache-write counter existed to sum. A file-format version would have to map the
                // old shape to exactly this, so the version field would carry no information. Pinned by
                // EconomicsStoreTest's old-shape arm, which loads a hand-written 11-key row.
                cacheWriteTokens = longOr(o, "cache_write_tokens"),
                outTokens = longOr(o, "out_tokens"),
            ),
            bytes = BucketBytes(
                reqBytes = longOr(o, "req_bytes"),
                upstreamBytes = longOr(o, "upstream_req_bytes"),
            ),
            tools = BucketTools(
                toolsEager = longOr(o, "tools_eager"),
                toolsDeferred = longOr(o, "tools_deferred"),
                deferralTurns = longOr(o, "deferral_turns"),
            ),
            rateLimited = longOr(o, "rate_limited"),
            cost = BucketCost(
                // V4-221: an hour written before the field has no `cost_usd` key and reads NULL, not
                // priced then, which is the true historical value; JSON null (an hour that stayed
                // unpriceable) reads null too.
                costUsd = (o["cost_usd"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
                unpricedTurns = longOr(o, "unpriced_turns"),
                // Oct 12: an hour written before the field has no key and reads NULL, never zero.
                failedTurns = long(o, "failed_turns"),
                // Oct 11: an hour written before the split has no `plan_turns` key and reads NULL, never zero: its
                // cost above mixes plan and key requests, which is the true historical value.
                planTurns = long(o, "plan_turns"),
                planValueUsd = (o["plan_value_usd"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
                planUnpricedTurns = long(o, "plan_unpriced_turns"),
            ),
        )
    }
}
