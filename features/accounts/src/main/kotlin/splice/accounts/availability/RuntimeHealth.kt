// What a runtime on this machine says about serving now, read from its own `GET /health`, which no runtime starts on.
//
// Dec 17, 2026: `splice accounts --available` listed inkling-tpu and bonsai-vast as AVAILABLE with a ready model while
// neither could answer. bonsai-vast's tunnel had no box behind it (connection refused), and inkling-tpu is a Rig gateway
// whose first request rents a GCP TPU v5p spot box at about 4.70 USD an hour: two review attempts rented three boxes and
// got no answer. A local provider has one login and nothing to hold, so its account always read open. The runtime's own
// answer is what says whether a turn would be served now.
package splice.accounts.availability

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import java.util.Locale

/** A runtime's word on serving now: [ready] false holds every model it serves, and [note] is said beside it. */
public data class RuntimeReading(val ready: Boolean, val note: String?)

/**
 * Reads a runtime's `GET /health` answer. Silence (no answer at all) is a runtime that is down, and 503 one still
 * loading its model (llama-server's word). A 2xx JSON body with `"ready": false` is a runtime that answers but would not
 * serve a turn now; its `status` says why (Rig's gateway says `sleeping`). Any other answer, a 404 from a runtime with
 * no such route included, says nothing against serving.
 *
 * A runtime that rents its machine on demand may say so in an `on_demand` object, `{"rents": "<machine>",
 * "usd_per_hour": <price>, "basis": "rate" | "cap"}`, so the list says that a request starts a paid rental and at
 * what price, rather than reading it as free. A rate is what the box costs now; a cap is the most a wake may cost.
 */
public class RuntimeHealth {
    private val json = Json { ignoreUnknownKeys = true }

    /** [status] null when nothing answered at [where] within the wait. Null when the answer says nothing either way. */
    public fun read(where: String, status: Int?, body: String): RuntimeReading? = when (status) {
        null -> RuntimeReading(ready = false, note = "runtime not answering at $where")
        HttpStatus.SERVICE_UNAVAILABLE -> RuntimeReading(ready = false, note = "runtime at $where is loading")
        in HttpStatus.OK..HttpStatus.MAX_SUCCESS -> parse(body)?.let { said(where, it) }
        else -> null
    }

    /** [provider] as its runtime's [reading] leaves it: held whole while not ready, its note said beside it. */
    public fun apply(provider: ProviderAvailability, reading: RuntimeReading?): ProviderAvailability = when {
        reading == null || !provider.status.usable -> provider
        !reading.ready -> provider.copy(
            status = AvailabilityStatus.NOT_READY,
            models = ProviderModelAvailability(
                readyModels = emptyList(),
                heldModels = provider.models.readyModels.map { HeldModel(it) } + provider.models.heldModels,
            ),
            earliestResetEpochSeconds = null,
            reason = reading.note ?: "runtime not ready",
        )
        reading.note != null -> provider.copy(reason = "${provider.reason} · ${reading.note}")
        else -> provider
    }

    private fun said(where: String, root: JsonObject): RuntimeReading? {
        val ready = (root["ready"] as? JsonPrimitive)?.booleanOrNull
        val rental = rental(root[ON_DEMAND] as? JsonObject)
        return when {
            ready == false -> {
                val state = JsonScalars.str(root, "status")?.takeIf(String::isNotBlank)
                val why = state?.let { "runtime at $where is not ready ($it)" } ?: "runtime at $where is not ready"
                RuntimeReading(ready = false, note = rental?.let { "$why; a request rents $it" } ?: why)
            }
            rental != null -> RuntimeReading(ready = true, note = "runs on a rented $rental")
            else -> null
        }
    }

    /** The machine a request rents and its stated hourly price; a rental with no price is still named as paid. */
    private fun rental(obj: JsonObject?): String? {
        val rents = JsonScalars.str(obj, "rents")?.takeIf(String::isNotBlank) ?: return null
        val price = (obj?.get("usd_per_hour") as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }
        // A cap (Rig's max_price while asleep) bounds what a wake may cost; a rate is what the box costs now.
        val bound = if (JsonScalars.str(obj, "basis") == CAP_BASIS) "up to" else "about"
        return price?.let { "$rents at $bound ${String.format(Locale.ROOT, "%.2f", it)} USD an hour" }
            ?: "$rents (paid)"
    }

    private fun parse(body: String): JsonObject? = try {
        json.parseToJsonElement(body) as? JsonObject
    } catch (failure: SerializationException) {
        HandledFailures.record("accounts.runtime_health.parse", failure)
        null
    }
}

private const val ON_DEMAND = "on_demand"
private const val CAP_BASIS = "cap"
