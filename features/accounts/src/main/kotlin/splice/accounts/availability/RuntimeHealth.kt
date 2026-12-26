// What a runtime on this machine says about serving now, read from its own `GET /health`.
//
// A local provider has one login and nothing to hold, so its account always read open, even when its runtime was down
// and no turn could be served. The runtime's own answer is what says whether a turn would be served now.
package splice.accounts.availability

import splice.core.wire.HttpStatus

/** A runtime that would not serve a turn now, and why ([note]). */
public data class RuntimeReading(val note: String)

/**
 * Reads a runtime's `GET /health` answer. Silence (no answer at all) is a runtime that is down, and 503 one still
 * loading its model (llama-server's word). Any other answer, a 404 from a runtime with no such route included, says
 * nothing against serving.
 */
public class RuntimeHealth {
    /** [status] null when nothing answered at [where] within the wait. Null when the answer says nothing against it. */
    public fun read(where: String, status: Int?): RuntimeReading? = when (status) {
        null -> RuntimeReading("runtime not answering at $where")
        HttpStatus.SERVICE_UNAVAILABLE -> RuntimeReading("runtime at $where is loading")
        else -> null
    }

    /** [provider] as its runtime's [reading] leaves it: held whole while its runtime would not serve. */
    public fun apply(provider: ProviderAvailability, reading: RuntimeReading?): ProviderAvailability =
        if (reading == null || !provider.status.usable) {
            provider
        } else {
            provider.copy(
                status = AvailabilityStatus.NOT_READY,
                models = ProviderModelAvailability(
                    readyModels = emptyList(),
                    heldModels = provider.models.readyModels.map { HeldModel(it) } + provider.models.heldModels,
                ),
                earliestResetEpochSeconds = null,
                reason = reading.note,
            )
        }
}
