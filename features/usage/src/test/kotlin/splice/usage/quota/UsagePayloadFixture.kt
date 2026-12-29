package splice.usage.quota

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.usage.QuotaView
import splice.core.util.WallClock
import splice.usage.UsageHead
import splice.usage.UsageHeadWarn
import splice.usage.UsageHeads

internal const val USAGE_NOW_MS = 1_788_000_000_000L

/** What /api/usage says of [head] at [USAGE_NOW_MS], warning from 80%. */
internal fun usageOf(head: String, quota: QuotaView? = null, ratelimit: RateLimitView? = null): JsonObject {
    val served = UsageHead(
        key = head,
        label = head,
        usage = HeadUsageSource { UsageView(0, 0, ratelimit, quota) },
        warn = UsageHeadWarn(warnPct = 80, warnTokens5h = 0),
    )
    val payloads = UsagePayloads(UsageHeads { listOf(served) }, WallClock { USAGE_NOW_MS })
    return Json.parseToJsonElement(payloads.usageJson()).jsonObject
        .getValue("heads").jsonArray.single().jsonObject.getValue("usage").jsonObject
}
