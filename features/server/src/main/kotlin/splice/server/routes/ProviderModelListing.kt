// NEW: 2026-12-15 — `GET /<command>/v1/models` and `GET /<command>/v1/models/<id>` on server mode's OpenAI route, read
// from the model catalog the door serves (TeamGateway.providerModels): the command's provider's rows of it, with
// splice.toml's rows, the provider's discovery filter and the gateway's model policy already applied, in both list
// shapes (ModelListWire), each by the id the route's completions send on to the provider's server. A pool's rows are
// the ones a member it has checked lists now, which is where a completion is placed (OpenAiRoute.ChatRelay); while no
// member is up, or none has a checked list, the list is refused as a completion would be, and a lookup of a model no
// member lists is answered as a completion on it is (PoolModelListing.missing).
//
// Until Dec 15, 2026 the route answered a pool's live observation, or relayed the provider server's own `/models` and
// read one model out of it for a lookup (ModelLookup), so it listed whatever that server listed and nothing the door
// decided.
package splice.server.routes

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import splice.core.model.ModelListWire
import splice.core.pool.UpstreamPool
import splice.core.server.UpstreamRefusal
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.pool.PoolModelListing
import splice.server.pool.PoolObservation
import splice.server.profile.ServerParts
import splice.server.relay.ServedCommand

internal class ProviderModelListing(private val parts: ServerParts, private val voice: RefusalVoice) {
    private val listed = ModelListWire()
    private val pools = PoolModelListing(voice)

    /** [command]'s models, or the one of them [id] names when it names one. */
    suspend fun answer(call: ApplicationCall, command: ServedCommand, id: String?) {
        val pool = parts.upstreams.pool(command)
        val refusal = pool?.let(::refusal)
        if (refusal != null) return pools.unavailable(call, refusal.message, refusal.retryAfterSeconds)
        val observed = pool?.let(parts.upstreams::observation)
        val rows = rows(command, observed)
            ?: return pools.unavailable(call, DOOR_NOT_OPEN, parts.limits.load.retryAfterSeconds)
        val body = if (id == null) listed.page(rows) else rows.firstOrNull { JsonScalars.str(it, "id") == id }
        when {
            body != null -> call.respondText(JsonWire.string(body), ContentType.Application.Json)
            pool != null && observed != null -> pools.missing(call, observed, pool.recheckSeconds)
            else -> voice.refuse(call, HttpStatus.NOT_FOUND, "${command.name} serves no model named $id")
        }
    }

    /** Why [pool] can take no completion now, which its list says too. */
    private fun refusal(pool: UpstreamPool): UpstreamRefusal? {
        val known = parts.upstreams.observation(pool)?.known
        return parts.upstreams.noneUp(pool)
            ?: UpstreamRefusal(NO_CHECKED_LIST, pool.recheckSeconds).takeIf { known == false }
    }

    /** The catalog's rows of [command]'s provider; of a pool's, the ones a member lists now ([observed]). */
    private suspend fun rows(command: ServedCommand, observed: PoolObservation?): List<JsonObject>? {
        val catalog = parts.carriers.gateway?.providerModels { _, names -> command.key in names } ?: return null
        return if (observed == null) {
            catalog
        } else {
            catalog.filter { row -> observed.rows.any { it.id == JsonScalars.str(row, "id") } }
        }
    }
}

// What a list is refused with before the daemon has opened the door whose catalog it reads.
private const val DOOR_NOT_OPEN = "the model catalog is not published yet; this server is still starting"

// What a pool's list is refused with while none of its members has a checked list of models.
private const val NO_CHECKED_LIST = "no current upstream model list is available"
