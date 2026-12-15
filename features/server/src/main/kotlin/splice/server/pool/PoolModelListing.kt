package splice.server.pool

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import splice.core.wire.HttpStatus
import splice.share.RefusalVoice

/** What a pool's completion is refused with while its model evidence cannot place it; its models list is the door's
 *  catalog's (ProviderModelListing), which says the same while no member is up or none has a checked list. */
internal class PoolModelListing(private val voice: RefusalVoice) {
    suspend fun missing(call: ApplicationCall, observed: PoolObservation?, retryAfter: Long) {
        if (observed?.known != true || observed.partial) {
            unavailable(call, "model availability is not known yet", retryAfter)
        } else {
            voice.refuse(call, HttpStatus.NOT_FOUND, "no current upstream lists the requested model")
        }
    }

    suspend fun unavailable(call: ApplicationCall, why: String, retryAfter: Long) {
        call.response.headers.append(HttpHeaders.RetryAfter, retryAfter.toString())
        voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, why)
    }
}
