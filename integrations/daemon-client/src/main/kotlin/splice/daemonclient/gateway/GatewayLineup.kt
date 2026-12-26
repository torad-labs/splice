// NEW: Nov 30, 2026 (0.7.0). The gateway's lineup as a CLI process reads it from the running daemon's GET /api/gateway:
// every provider the gateway knows, served or left out with the gateway's own reason, and how many models it serves.
// `splice status`, `splice doctor` and `splice usage --json` read what is served
// here, from the one process that knows it. They used to walk splice.toml's heads and guess from credential files, and
// on Nov 30, 2026 status listed 11 heads and missed a provider the gateway served 9 models from.
package splice.daemonclient.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.head.RateLimitHealth
import splice.core.json.SpliceJson
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.HeadRuntime
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead

/** One provider as the gateway has it. */
public data class GatewayProvider(
    public val key: String,
    /** The name a person knows it by (`ChatGPT`, `Kimi`), the gateway's own label. */
    public val label: String = key,
    /** Why the gateway left it out, in words that say what to do; null while it serves it. */
    public val leftOut: String? = null,
    /** Served only to Claude Desktop, through its own launcher, never to `claude`. */
    public val desktopOnly: Boolean = false,
    /** The models the gateway serves from it now. */
    public val servedModels: Int = 0,
    /** The gateway's note when a plan window is full: a reading, never a refusal. */
    public val quotaNote: String? = null,
    /** The key the daemon keeps its books under, which its /health readings and logins name it by; null when left
     *  out. */
    public val booksKey: String? = null,
    /** Each request field its turns ran without because splice does not know it, to how many turns that was. */
    public val leftOutFields: Map<String, Long> = emptyMap(),
) {
    public val served: Boolean get() = leftOut == null

    /** Every key the daemon may name this provider's readings and logins by. */
    public val keys: Set<String> get() = setOf(key) + listOfNotNull(booksKey)
}

/** Every provider the gateway knows, in its order, and each provider splice.toml declares that the gateway could not
 *  start, with why ([unbuilt], in key order). */
public data class GatewayLineup(
    public val providers: List<GatewayProvider>,
    public val unbuilt: Map<String, String> = emptyMap(),
    /** Each served provider's error counters since the daemon started it, by provider key. */
    public val health: Map<String, HeadRuntime> = emptyMap(),
) {
    public val served: List<GatewayProvider> get() = providers.filter { it.served }

    /** The provider [key] (a provider or books key) belongs to, or null when none claims it. */
    public fun owning(key: String): GatewayProvider? = providers.firstOrNull { key in it.keys }
}

/** The lineup, or why it is not known. */
public sealed class GatewayRead {
    public data class Read(public val lineup: GatewayLineup) : GatewayRead()

    /** [reason] completes "what the gateway serves is unknown: ...". */
    public data class Unknown(public val reason: String) : GatewayRead()
}

/** Where a CLI reads the lineup from: the running daemon on its control port. A seam, so a test hands one in. */
public fun interface GatewaySource {
    public fun read(port: Int, env: EnvReader): GatewayRead
}

/** Reads the lineup over loopback with this shell's management key. */
public class LoopbackGateway : GatewaySource {
    private val json = GatewayLineupJson()

    override fun read(port: Int, env: EnvReader): GatewayRead = when (val key = MgmtKeyFile().read(env)) {
        MgmtKeyRead.Absent -> GatewayRead.Unknown("this shell's state dir holds no management key")
        is MgmtKeyRead.Unreadable -> GatewayRead.Unknown("the management key could not be read (${key.reason})")
        is MgmtKeyRead.Present -> {
            val reply = ControlPlaneClient.send("http://127.0.0.1:$port$GATEWAY_ROUTE", "GET", key.key)
            when {
                reply == null -> GatewayRead.Unknown("the daemon did not answer $GATEWAY_ROUTE")
                reply.status !in ControlPlaneClient.OK_RANGE -> GatewayRead.Unknown(
                    json.error(reply.body) ?: "the daemon answered $GATEWAY_ROUTE with HTTP ${reply.status}",
                )
                else -> json.parse(reply.body)?.let(GatewayRead::Read)
                    ?: GatewayRead.Unknown("the daemon's $GATEWAY_ROUTE answered something else")
            }
        }
    }
}

/** The body of GET /api/gateway, read into a [GatewayLineup]. */
public class GatewayLineupJson {
    private val json = SpliceJson.ignoreUnknown

    /** The lineup in [body], or null when it is not that route's answer. */
    public fun parse(body: String): GatewayLineup? {
        val root = JsonScalars.objectOrNull(json, body) ?: return null
        val rows = (root["providers"] as? JsonArray ?: return null).filterIsInstance<JsonObject>()
        val unbuilt = (root["unbuilt_providers"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull {
            val key = JsonScalars.str(it, "key") ?: return@mapNotNull null
            key to (JsonScalars.str(it, "reason") ?: "`splice logs` says why")
        }
        val health = rows.mapNotNull { row ->
            val key = JsonScalars.str(row, "key") ?: return@mapNotNull null
            (row["health"] as? JsonObject)?.let { key to health(key, it) }
        }
        return GatewayLineup(rows.mapNotNull(::provider), unbuilt.toMap(sortedMapOf()), health.toMap())
    }

    /** The `error` sentence of a refusal, which says why (the gateway is still opening), or null. */
    public fun error(body: String): String? = JsonScalars.objectOrNull(json, body)?.let { JsonScalars.str(it, "error") }

    private fun provider(row: JsonObject): GatewayProvider? {
        val key = JsonScalars.str(row, "key") ?: return null
        val status = JsonScalars.str(row, "account_status")
        val detail = JsonScalars.str(row, "account_detail")
        return GatewayProvider(
            key = key,
            label = JsonScalars.str(row, "label") ?: key,
            leftOut = if (status == NEEDS_SIGNIN) detail ?: "left out" else null,
            desktopOnly = (row["desktop_only"] as? JsonPrimitive)?.booleanOrNull == true,
            servedModels = JsonScalars.int(row, "served_count") ?: 0,
            quotaNote = detail.takeIf { status == QUOTA_FULL },
            booksKey = JsonScalars.str(row, "books_key"),
            leftOutFields = leftOutFields(row),
        )
    }

    private fun leftOutFields(row: JsonObject): Map<String, Long> =
        (row["left_out_fields"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { entry ->
            val field = JsonScalars.str(entry, "field") ?: return@mapNotNull null
            JsonScalars.long(entry, "turns")?.let { field to it }
        }.toMap()

    /** A provider's `health`, written under the names a head's /api/heads entry uses. */
    private fun health(key: String, health: JsonObject): HeadRuntime {
        val providerTurns = JsonScalars.long(health, "provider_rate_limit_turns")?.takeIf { it >= 0 }
        val heldTurns = JsonScalars.long(health, "cooldown_held_turns")?.takeIf { it >= 0 }
        val rates = if (providerTurns == null || heldTurns == null) null else RateLimitHealth(providerTurns, heldTurns)
        return HeadRuntime(
            key = key,
            localOriginErrors = JsonScalars.long(health, "localOriginErrors") ?: 0L,
            providerErrors = JsonScalars.long(health, "providerErrors") ?: 0L,
            rateLimit = rates,
        )
    }
}

private const val GATEWAY_ROUTE = "/api/gateway"

// The account_status words GatewayProviderSnapshots writes: a provider the gateway left out, and one whose plan window
// is full while it still serves.
private const val NEEDS_SIGNIN = "needs_signin"
private const val QUOTA_FULL = "quota_full"
