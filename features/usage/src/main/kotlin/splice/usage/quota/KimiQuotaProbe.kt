// NEW: Kimi usage probe — GET <base>/v1/usages. Owns the URL, header map, and body parser.
package splice.usage.quota

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.auth.AuthProvider
import splice.core.usage.QuotaSlots
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.usage.SEVEN_DAYS_SECONDS
import splice.core.util.WallClock

internal class KimiQuotaProbe(
    client: HttpClient,
    baseUrl: String,
    auth: AuthProvider,
    clock: WallClock,
) : QuotaProbe {
    private val inner = BearerGetProbe(
        client,
        baseUrl.trimEnd('/') + "/v1/usages",
        auth,
        KimiQuotaParser(),
        clock,
        extraHeaders = mapOf("Accept" to "application/json"),
    )

    override suspend fun probe(): QuotaSnapshot? = inner.probe()
}

internal class KimiQuotaParser : QuotaParse {
    private val slots = QuotaSlots()
    private val scalars = QuotaScalars()

    override fun parse(body: JsonObject, now: Long): QuotaSnapshot? {
        val weekly = (body["usage"] as? JsonObject)?.let { remainingWindow(it, SEVEN_DAYS_SECONDS) }
        val rows = (body["limits"] as? JsonArray).orEmpty().mapNotNull { row ->
            val obj = row as? JsonObject ?: return@mapNotNull null
            val window = obj["window"] as? JsonObject
            val seconds = windowSeconds(window) ?: return@mapNotNull null
            (obj["detail"] as? JsonObject)?.let { remainingWindow(it, seconds) }
        }
        val windows = rows + listOfNotNull(weekly)
        if (windows.isEmpty()) return null
        val membership = (body["user"] as? JsonObject)?.get("membership") as? JsonObject
        val plan = scalars.str(membership?.get("level"))
        return slots.snapshot(windows, plan?.removePrefix("LEVEL_")?.lowercase(), now)
    }

    private fun windowSeconds(window: JsonObject?): Long? {
        val duration = scalars.int(window?.get("duration")) ?: return null
        return when (scalars.str(window?.get("timeUnit"))) {
            "TIME_UNIT_SECOND" -> duration
            "TIME_UNIT_HOUR" -> duration * SECONDS_PER_HOUR
            "TIME_UNIT_DAY" -> duration * SECONDS_PER_DAY
            else -> duration * SECONDS_PER_MINUTE
        }
    }

    private fun remainingWindow(detail: JsonObject, seconds: Long): QuotaWindow? {
        val limit = scalars.num(detail["limit"])?.takeIf { it > 0 } ?: return null
        val remaining = scalars.num(detail["remaining"]) ?: return null
        val used = ((1.0 - remaining / limit) * PERCENT).coerceIn(0.0, PERCENT)
        return QuotaWindow(used, scalars.iso(detail["resetTime"], "kimi_quota.parse_reset"), seconds)
    }
}

private const val PERCENT = 100.0
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L
private const val SECONDS_PER_DAY = 86_400L
