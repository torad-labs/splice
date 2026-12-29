// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): GET /api/peers also lists the sessions on this
// machine's owner's other machines, as ordinary rows (TailnetPeerRows). [entries], which the share listener's GET /peers
// reads, stays this machine's own sessions alone.
package splice.sessions.peercontrol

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
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.http.JsonBody
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peer.store.RevokeReason
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.sessions.peerhost.owner.PeerOwnerRetirement
import splice.sessions.registry.SessionRecord
import java.util.concurrent.TimeUnit

private const val PRUNE_SHAPE =
    "body must be {\"staleDays\": N, \"purge\": B, \"dryRun\": B}, each optional; " +
        "purge and dryRun must be true or false"

/** The management-key routes that make, list, prune, revoke and rotate peers (spec 3.2). */
public class PeerManagementRoutes(
    private val parts: PeerParts,
    private val rate: PeerSendRate,
    private val limits: PeerLimits,
    private val remote: TailnetPeerRows,
) {
    private val store = parts.store
    private val ownerProcesses = PeerOwnerProcesses()
    private val retirement = PeerOwnerRetirement(parts.store, parts.log, parts.seatd)
    private val jsonBody = JsonBody()

    /** GET /api/peers: sweeps stale peers, then lists registered peers plus live seatd seats (including pipes), then
     *  the sessions on the owner's other machines, each under its plain name unless one here has it too. */
    public suspend fun list(call: ApplicationCall) {
        val local = entries(sweep = true)
        val names = remote.localNames(
            local.flatMap { entry -> listOf("name", "seat", "displayName").mapNotNull { JsonScalars.str(entry, it) } },
        )
        val others = remote.listed(names).map(remote::row)
        val body = buildJsonObject {
            put("peers", JsonArray(local + others))
            put("coordination", PEER_GUIDE)
        }
        PeerReplies.ok(HttpStatusCode.OK, body).send(call)
    }

    /** Every registered peer, then every live seatd seat no peer matched, each as GET /api/peers describes it. With
     *  [sweep], stale peers are retired first; the tailnet's read of the list retires nothing. */
    public suspend fun entries(sweep: Boolean): List<JsonObject> {
        if (sweep) retirement.sweep().forEach { name -> dropRuntime(name, purge = false) }
        val liveSeats = parts.seatd?.listSeats()?.filter { it.alive }.orEmpty()
        val records = parts.registry.read()
        val matchedSeats = mutableSetOf<String>()
        val snap = parts.routingSnapshot()
        val registered = snap.peers.values.sortedBy { it.name }.map { config ->
            val seat = parts.registeredSeat(snap, config, liveSeats)
            seat?.let { matchedSeats += it.seat }
            describe(snap, config, seat, records)
        }
        val discovered = liveSeats
            .filterNot { it.seat in matchedSeats }
            .map { seat ->
                val socket = HarnessPeerDrivers.PeerSeatTargets.registryRecordFor(records, seat)
                    ?.process?.messagingSocketPath
                Describe.seat(seat, socket)
            }
        return registered + discovered
    }

    /** POST /api/peers/prune: retires dead/gone-seat owners and optionally prunes stale persistent registrations. */
    public suspend fun prune(call: ApplicationCall) {
        val body = jsonBody.parseOptional(call)
        val staleDays = JsonScalars.long(body, "staleDays")
        if (staleDays != null && staleDays < 1L) {
            PeerReplies.refuse(HttpStatusCode.BadRequest, "staleDays must be at least 1").send(call)
            return
        }
        val purge = flag(body, "purge")
        val dryRun = flag(body, "dryRun")
        if (purge == null || dryRun == null) {
            PeerReplies.refuse(HttpStatusCode.BadRequest, PRUNE_SHAPE).send(call)
            return
        }
        val retired = if (dryRun) {
            staleOwnerCandidates()
        } else {
            retirement.sweep().onEach { dropRuntime(it, purge) }
        }
        val stale = stalePersistentCandidates(staleDays, retired.toSet())
        val pruned = if (dryRun) stale.map { it.name } else pruneStale(stale, purge)
        PeerReplies.ok(HttpStatusCode.OK, Describe.pruneResult(retired, pruned, dryRun, purge)).send(call)
    }

    /** The switch [key] of [body]: false when left out, null when it is not a JSON true or false or [body] is no
     *  object, so a preview asked for in another shape never runs as the removal. */
    private fun flag(body: JsonObject?, key: String): Boolean? {
        val value = (body ?: return null)[key] ?: return false
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    }

    /** DELETE /api/peers/{name}: drops the key first, then stops the helper; the journal stays unless purge=true. */
    public suspend fun revoke(call: ApplicationCall) {
        val name = call.parameters[PEER_NAME_PARAM].orEmpty()
        val purge = call.request.queryParameters["purge"] == "true"
        revoked(name, purge).send(call)
    }

    /** Resolves the thread's registered name, including an existing peer attached under its original name. */
    public suspend fun detachCodex(call: ApplicationCall) {
        val thread = call.parameters["thread"]
        val seen = store.snapshot
        val name = seen.codexes.entries.singleOrNull { it.value.thread == thread }?.key
        val answer = if (name == null) {
            PeerReplies.refuse(HttpStatusCode.NotFound, NO_PEER)
        } else {
            val createdAt = seen.peers[name]?.createdAt
            revoked(name, call.request.queryParameters["purge"] == "true") { now ->
                now.codexes[name]?.thread == thread && now.peers[name]?.createdAt == createdAt
            }
        }
        answer.send(call)
    }

    /** POST /api/peers/{name}/rotate: a new peer.key; the old key fails at once. */
    public suspend fun rotate(call: ApplicationCall) {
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

    private suspend fun revoked(
        name: String,
        purge: Boolean,
        stillApplies: RevokeReason? = null,
    ): PeerAnswer {
        if (!store.wellFormed(name) || !store.revoke(name, stillApplies = stillApplies)) {
            return PeerReplies.refuse(HttpStatusCode.NotFound, NO_PEER)
        }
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
        val snap = store.snapshot
        val liveSeats = parts.seatd?.liveSeatNames()
        val desktopChats = DesktopProjectChatLiveness()
        return snap.peers.values.sortedBy { it.name }.mapNotNull { peer ->
            if (peer.name.startsWith("dp-")) {
                peer.name.takeIf { !desktopChats.isLive(peer.name, peer.cwd) }
            } else {
                val owner = snap.nativeOwners[peer.name]
                val deadOwner = owner != null && !ownerProcesses.live(owner)
                val seat = snap.labels[peer.name]?.seat
                val goneSeat = seat != null && liveSeats?.contains(seat) == false
                peer.name.takeIf { deadOwner || goneSeat }
            }
        }
    }

    private fun stalePersistentCandidates(staleDays: Long?, alreadyRetired: Set<String>): List<StalePeer> {
        if (staleDays == null) return emptyList()
        val snap = store.snapshot
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(staleDays)
        return snap.peers.keys.sorted()
            .filter { it !in alreadyRetired }
            .map { StalePeer(it, cutoff) }
            .filter { isStale(it, snap) }
    }

    private fun isStale(stale: StalePeer, snap: PeerSnapshot): Boolean {
        val peer = snap.peers[stale.name] ?: return false
        val activeAt = maxOf(peer.createdAt, parts.mail?.lastActivityAt(peer.name) ?: 0L)
        return peer.name !in snap.nativeOwners && activeAt < stale.cutoff
    }

    /** Revokes each of [stale] that is still stale at its turn: one that got mail, or was registered anew, since the
     *  look that chose it stays. The names it revoked. */
    private suspend fun pruneStale(stale: List<StalePeer>, purge: Boolean): List<String> =
        stale.filter { candidate ->
            store.revoke(candidate.name) { now -> isStale(candidate, now) }
                .also { revoked -> if (revoked) dropRuntime(candidate.name, purge) }
        }.map { it.name }

    private fun describe(
        snap: PeerSnapshot,
        config: PeerConfig,
        seat: SeatdSeat?,
        records: List<SessionRecord>,
    ): JsonObject {
        val counts = parts.mail?.counts(config.name)
        val (pid, alive, socket) = runtimeOf(snap, config.name, seat, records)
        val label = snap.labels[config.name]
        val seatName = seat?.seat ?: label?.seat
        val displayName = label?.displayName ?: seatName ?: config.name
        val limit = limits.of(config.name)
        val transport = PeerMcpWire.transportOf(
            seat = seat,
            isCodex = config.name in snap.codexes,
            isNative = config.name in snap.nativeInboxes,
        )
        return buildJsonObject {
            put("name", config.name)
            put("peerId", config.name)
            put("quietUpdates", true)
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
        snap: PeerSnapshot,
        name: String,
        seat: SeatdSeat?,
        records: List<SessionRecord>,
    ): Triple<Long?, Boolean, String?> = if (name in snap.nativeInboxes) {
        val owner = snap.nativeOwners[name]
        val live = owner?.takeIf(ownerProcesses::live)
        val record = live?.let {
            HarnessPeerDrivers.PeerSeatTargets.ownerRecordFor(records, it, legacy = name !in snap.harnesses)
        }
        Triple(owner?.pid ?: seat?.pid, live != null, record?.process?.messagingSocketPath)
    } else {
        val helper = parts.helpers?.running(name)
        Triple(helper?.pid, helper != null, helper?.socket)
    }

    /** A registered peer with no owner and no activity since [cutoff] (epoch ms). */
    private data class StalePeer(val name: String, val cutoff: Long)

    private object Describe {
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
