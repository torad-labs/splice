package splice.app.control.peer

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.app.peer.owner.PeerOwnerRetirement
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.http.JsonBody
import splice.sessions.peer.PeerConfig
import splice.sessions.peer.owner.PeerOwnerProcesses
import splice.sessions.peer.store.PeerLimits
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import java.util.concurrent.TimeUnit

/** The management-key routes that make, list, prune, revoke and rotate peers (spec 3.2). */
internal class PeerManagementRoutes(
    private val parts: PeerParts,
    private val rate: PeerSendRate,
    private val limits: PeerLimits,
) {
    private val store = parts.store
    private val ownerProcesses = PeerOwnerProcesses()
    private val retirement = PeerOwnerRetirement(parts.store, parts.log, parts.seatd)
    private val jsonBody = JsonBody()

    /** GET /api/peers: sweeps stale peers, then lists registered peers plus live seatd seats (including pipes). */
    suspend fun list(call: ApplicationCall) {
        retirement.sweep().forEach { name -> dropRuntime(name, purge = false) }
        val liveSeats = parts.seatd?.listSeats()?.filter { it.alive }.orEmpty()
        val records = parts.registry.read()
        val matchedSeats = mutableSetOf<String>()
        val registered = store.list().map { config ->
            val seat = matchSeat(config, liveSeats)
            seat?.let { matchedSeats += it.seat }
            describe(config, seat, records)
        }
        val discovered = liveSeats
            .filterNot { it.seat in matchedSeats }
            .map { seat ->
                val socket = HarnessPeerDrivers.PeerSeatTargets.registryRecordFor(records, seat)
                    ?.process?.messagingSocketPath
                Describe.seat(seat, socket)
            }
        PeerReplies.ok(HttpStatusCode.OK, buildJsonObject { put("peers", JsonArray(registered + discovered)) })
            .send(call)
    }

    /** POST /api/peers/prune: retires dead/gone-seat owners and optionally prunes stale persistent registrations. */
    suspend fun prune(call: ApplicationCall) {
        val body = jsonBody.parse(call)
        val staleDays = JsonScalars.long(body, "staleDays")
        if (staleDays != null && staleDays < 1L) {
            PeerReplies.refuse(HttpStatusCode.BadRequest, "staleDays must be at least 1").send(call)
            return
        }
        val purge = (body?.get("purge") as? JsonPrimitive)?.booleanOrNull == true
        val dryRun = (body?.get("dryRun") as? JsonPrimitive)?.booleanOrNull == true
        val retired = if (dryRun) {
            staleOwnerCandidates()
        } else {
            retirement.sweep().onEach { dropRuntime(it, purge) }
        }
        val pruned = stalePersistentCandidates(staleDays, retired.toSet())
        if (!dryRun) {
            pruned.forEach { name -> if (store.revoke(name)) dropRuntime(name, purge) }
        }
        PeerReplies.ok(HttpStatusCode.OK, Describe.pruneResult(retired, pruned, dryRun, purge)).send(call)
    }

    /** DELETE /api/peers/{name}: drops the key first, then stops the helper; the journal stays unless purge=true. */
    suspend fun revoke(call: ApplicationCall) {
        val name = call.parameters[PEER_NAME_PARAM].orEmpty()
        val purge = call.request.queryParameters["purge"] == "true"
        revoked(name, purge).send(call)
    }

    /** Resolves the thread's registered name, including an existing peer attached under its original name. */
    suspend fun detachCodex(call: ApplicationCall) {
        val thread = call.parameters["thread"]
        val name = store.codexThreads.entries.singleOrNull { it.value.thread == thread }?.key
        val answer = if (name == null) {
            PeerReplies.refuse(HttpStatusCode.NotFound, NO_PEER)
        } else {
            revoked(name, call.request.queryParameters["purge"] == "true")
        }
        answer.send(call)
    }

    /** POST /api/peers/{name}/rotate: a new peer.key; the old key fails at once. */
    suspend fun rotate(call: ApplicationCall) {
        val name = call.parameters[PEER_NAME_PARAM].orEmpty()
        val keyFile = if (store.wellFormed(name)) store.rotate(name) else null
        val answer = if (keyFile == null) {
            PeerReplies.refuse(HttpStatusCode.NotFound, NO_PEER)
        } else {
            parts.log("[peers] rotated the key of ${LogSafe.str(name)}\n")
            PeerReplies.ok(HttpStatusCode.OK, buildJsonObject { put("keyFile", keyFile.toString()) })
        }
        answer.send(call)
    }

    private suspend fun revoked(name: String, purge: Boolean): PeerAnswer {
        if (!store.wellFormed(name) || !store.revoke(name)) return PeerReplies.refuse(HttpStatusCode.NotFound, NO_PEER)
        val purged = dropRuntime(name, purge)
        parts.log("[peers] revoked ${LogSafe.str(name)}\n")
        return PeerReplies.ok(
            HttpStatusCode.OK,
            buildJsonObject {
                put("revoked", name)
                put("purged", purged)
            },
        )
    }

    private suspend fun dropRuntime(name: String, purge: Boolean): Boolean {
        rate.forget(name)
        limits.forget(name)
        parts.helpers?.stop(name)
        val mail = parts.mail
        val purged = purge && mail != null
        if (purged) mail.purge(name)
        return purged
    }

    private suspend fun staleOwnerCandidates(): List<String> {
        val liveSeats = parts.seatd?.listSeats()?.filter { it.alive }?.map { it.seat }?.toSet()
        return store.list().mapNotNull { peer ->
            val owner = store.nativeOwners[peer.name]
            val deadOwner = owner != null && !ownerProcesses.live(owner)
            val seat = store.labels[peer.name]?.seat
            val goneSeat = seat != null && liveSeats?.contains(seat) == false
            peer.name.takeIf { deadOwner || goneSeat }
        }
    }

    private fun stalePersistentCandidates(staleDays: Long?, alreadyRetired: Set<String>): List<String> {
        if (staleDays == null) return emptyList()
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(staleDays)
        return store.list().mapNotNull { peer ->
            val persistent = peer.name !in store.nativeOwners && peer.name !in alreadyRetired
            val activeAt = maxOf(peer.createdAt, parts.mail?.lastActivityAt(peer.name) ?: 0L)
            peer.name.takeIf { persistent && activeAt < cutoff }
        }
    }

    private fun matchSeat(config: PeerConfig, liveSeats: List<SeatdSeat>): SeatdSeat? {
        if (liveSeats.isEmpty()) return null
        val label = store.labels[config.name]
        val ownerPid = store.nativeOwners[config.name]?.pid
        return parts.seatd?.matchSeat(liveSeats, config.name, ownerPid, config.sessionId, label?.seat)
    }

    private fun describe(config: PeerConfig, seat: SeatdSeat?, records: List<SessionRecord>): JsonObject {
        val counts = parts.mail?.counts(config.name)
        val (pid, alive, socket) = runtimeOf(config.name, seat, records)
        val label = store.labels[config.name]
        val seatName = seat?.seat ?: label?.seat
        val displayName = label?.displayName ?: seatName ?: config.name
        val limit = limits.of(config.name)
        val transport = Describe.transportOf(
            seat = seat,
            isCodex = config.name in store.codexThreads,
            isNative = config.name in store.nativeInboxes,
        )
        return buildJsonObject {
            put("name", config.name)
            put("peerId", config.name)
            put("displayName", displayName)
            seatName?.let { put("seat", it) }
            put("transport", transport)
            put("sessionId", seat?.hostSession ?: config.sessionId)
            put("pid", pid)
            put("alive", alive)
            put("socket", socket)
            putJsonArray("sendTo") { config.sendTo.forEach { add(JsonPrimitive(it)) } }
            putJsonObject("limit") {
                put("perMinute", limit.perMinute)
                put("burst", limit.burst)
            }
            put("webhook", Describe.webhook(config, parts.mail?.lastWebhookOutcome(config.name)))
            putJsonObject("inbox") {
                put("total", counts?.total ?: 0L)
                put("unread", counts?.unread ?: 0L)
            }
        }
    }

    private fun runtimeOf(
        name: String,
        seat: SeatdSeat?,
        records: List<SessionRecord>,
    ): Triple<Long?, Boolean, String?> = if (name in store.nativeInboxes) {
        val owner = store.nativeOwners[name]
        val record = owner?.let { o ->
            records.firstOrNull { it.availability != SessionAvailability.GONE && it.process.pid == o.pid }
        }
        val ownerLive = owner != null && ownerProcesses.live(owner)
        val alive = record != null || ownerLive
        Triple(owner?.pid ?: seat?.pid, alive, record?.process?.messagingSocketPath)
    } else {
        val helper = parts.helpers?.running(name)
        Triple(helper?.pid, helper != null, helper?.socket)
    }

    private object Describe {
        fun transportOf(seat: SeatdSeat?, isCodex: Boolean, isNative: Boolean): String = when {
            isCodex -> "codex"
            isNative && seat?.isPipe == true -> "native-pipe"
            isNative -> "native"
            else -> "helper"
        }

        fun webhook(config: PeerConfig, lastOutcome: String?) = config.webhook?.let { webhook ->
            buildJsonObject {
                put("url", webhook.url)
                put("enabled", webhook.enabled)
                put("lastOutcome", lastOutcome)
            }
        } ?: JsonNull

        fun seat(seat: SeatdSeat, socket: String?): JsonObject {
            val peerId = seat.pid?.let { "cc-$it" } ?: seat.seat
            val transport = PeerMcpWire.seatTransportOf(seat, socket != null)
            return buildJsonObject {
                put("name", seat.seat)
                put("peerId", peerId)
                put("displayName", seat.seat)
                put("seat", seat.seat)
                put("transport", transport)
                put("source", "seatd")
                seat.activity?.let { put("activity", it) }
                put("sessionId", seat.hostSession ?: seat.seat)
                put("pid", seat.pid)
                put("alive", seat.alive)
                put("socket", socket)
                putJsonArray("sendTo") { add(JsonPrimitive("*")) }
                put("webhook", JsonNull)
                putJsonObject("inbox") {
                    put("total", 0L)
                    put("unread", 0L)
                }
            }
        }

        fun pruneResult(retired: List<String>, pruned: List<String>, dryRun: Boolean, purge: Boolean): JsonObject =
            buildJsonObject {
                putJsonArray("retired") { retired.forEach { add(JsonPrimitive(it)) } }
                putJsonArray("pruned") { pruned.forEach { add(JsonPrimitive(it)) } }
                put("dryRun", dryRun)
                put("purged", purge && !dryRun)
            }
    }
}
