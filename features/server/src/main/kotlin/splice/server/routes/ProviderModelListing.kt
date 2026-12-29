// NEW: 2026-12-15 — `GET /<command>/v1/models` and `GET /<command>/v1/models/<id>` on server mode's OpenAI route, read
// from the model catalog the door serves (TeamGateway.providerModels): the command's provider's rows of it, with
// splice.toml's rows, the provider's discovery filter and the gateway's model policy already applied, in both list
// shapes (ModelListWire), each by the id the route's completions send on to the provider's server. A pool's rows are
// the ones a member it has checked lists now, which is where a completion is placed (OpenAiRoute.ChatRelay); while no
// member is up, or none has a checked list, the list is refused as a completion would be, and a lookup of a model no
// member lists is answered as a completion on it is (PoolModelListing.missing). One state of the pool decides all of
// that: the catalog is read from the pool too, so an answer takes the two only when the pool read the same before and
// after the catalog.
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
        val reading = read(command, pool)
        val (observed, catalog) = reading
        val refusal = refusal(pool, reading)
        if (refusal != null) return pools.unavailable(call, refusal.message, refusal.retryAfterSeconds)
        val rows = catalog?.let { listedNow(it, observed) }
            ?: return pools.unavailable(call, DOOR_NOT_OPEN, parts.limits.load.retryAfterSeconds)
        val body = if (id == null) listed.page(rows) else rows.firstOrNull { JsonScalars.str(it, "id") == id }
        when {
            body != null -> call.respondText(JsonWire.string(body), ContentType.Application.Json)
            pool != null && observed != null -> pools.missing(call, observed, pool.recheckSeconds)
            else -> voice.refuse(call, HttpStatus.NOT_FOUND, "${command.name} serves no model named $id")
        }
    }

    /** The catalog's rows of [command]'s provider and its pool's model evidence, as they stood together: both are read
     *  again while the pool moves under the catalog's read, a few times over; not settled when it moved under every
     *  one. */
    private suspend fun read(command: ServedCommand, pool: UpstreamPool?): Reading {
        var observed = pool?.let(parts.upstreams::observation)
        repeat(CATALOG_READS) {
            val catalog = parts.carriers.gateway?.providerModels { _, names -> command.key in names }
            val after = pool?.let(parts.upstreams::observation)
            if (after == observed) return Reading(observed, catalog)
            observed = after
        }
        return Reading(observed, catalog = null, settled = false)
    }

    /** Why [pool] can take no completion now, or has no list to give, which its list says too; null without a pool. */
    private fun refusal(pool: UpstreamPool?, reading: Reading): UpstreamRefusal? = pool?.let {
        parts.upstreams.noneUp(it)
            ?: UpstreamRefusal(POOL_MOVING, it.recheckSeconds).takeIf { !reading.settled }
            ?: UpstreamRefusal(NO_CHECKED_LIST, it.recheckSeconds).takeIf { reading.observed?.known == false }
    }

    /** Of a pool's [catalog] rows, the ones a member lists now ([observed]); all of them without a pool. */
    private fun listedNow(catalog: List<JsonObject>, observed: PoolObservation?): List<JsonObject> =
        if (observed == null) {
            catalog
        } else {
            val listed = observed.rows.mapTo(HashSet()) { it.id }
            catalog.filter { JsonScalars.str(it, "id") in listed }
        }

    /** What the pool and the catalog read as; [settled] when the pool read the same before and after the catalog. */
    private data class Reading(
        val observed: PoolObservation?,
        val catalog: List<JsonObject>?,
        val settled: Boolean = true,
    )
}

// why: a pool's evidence changes when a member's check does, seconds apart; three reads that each cross a change mean
// the pool is not settling, and the caller is told so instead of this request reading on without end.
private const val CATALOG_READS = 3

// What a list is refused with when the pool's members changed under each read of the catalog.
private const val POOL_MOVING = "the upstreams of this pool are changing; no settled model list is available yet"

// What a list is refused with before the daemon has opened the door whose catalog it reads.
private const val DOOR_NOT_OPEN = "the model catalog is not published yet; this server is still starting"

// What a pool's list is refused with while none of its members has a checked list of models.
private const val NO_CHECKED_LIST = "no current upstream model list is available"
