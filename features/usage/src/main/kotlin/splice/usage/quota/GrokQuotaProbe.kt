// NEW: SuperGrok billing probe — GET cli-chat-proxy.grok.com/v1/billing?format=credits. Owns the
// URL, the xAI header map, and the body parser.
package splice.usage.quota

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import splice.core.auth.AuthProvider
import splice.core.usage.QuotaSlots
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.usage.SEVEN_DAYS_SECONDS
import splice.core.util.WallClock

internal class GrokQuotaProbe(
    client: HttpClient,
    auth: AuthProvider,
    clock: WallClock,
) : QuotaProbe {
    private val inner = BearerGetProbe(
        client,
        GROK_BILLING_URL,
        auth,
        GrokQuotaParser(),
        clock,
        extraHeaders = linkedMapOf(
            "Accept" to "application/json",
            "x-grok-client-mode" to "cli",
            "x-grok-client-version" to GROK_CLIENT_VERSION,
            "X-XAI-Token-Auth" to "xai-grok-cli",
        ),
    )

    override suspend fun probe(): QuotaSnapshot? = inner.probe()
}

internal class GrokQuotaParser : QuotaParse {
    private val slots = QuotaSlots()
    private val scalars = QuotaScalars()

    /** A body with no `creditUsagePercent` is no reading, even when it names its period (Oct 10, 2026: a quiet week
     *  answered that way). xAI's own client reads the field as optional, so its absence says nothing about use, and a
     *  zero made from it would be a figure splice invented. UsageAnswer turns it into "the provider reported no usage",
     *  never 0% and never the last week's reading kept as today's. */
    override fun parse(body: JsonObject, now: Long): QuotaSnapshot? {
        val config = body["config"] as? JsonObject ?: return null
        val period = config["currentPeriod"] as? JsonObject
        val used = scalars.num(config["creditUsagePercent"]) ?: return null
        val monthly = scalars.str(period?.get("type"))?.contains("MONTH") == true
        val seconds = if (monthly) THIRTY_DAYS_SECONDS else SEVEN_DAYS_SECONDS
        val reset = scalars.iso(period?.get("end"), "grok_quota.parse_reset")
        val window = QuotaWindow(used, reset, seconds)
        return slots.snapshot(listOf(window), null, now)
    }
}

private const val GROK_BILLING_URL = "https://cli-chat-proxy.grok.com/v1/billing?format=credits"
private const val GROK_CLIENT_VERSION = "0.2.93"
private const val THIRTY_DAYS_SECONDS = 30 * 86_400L
