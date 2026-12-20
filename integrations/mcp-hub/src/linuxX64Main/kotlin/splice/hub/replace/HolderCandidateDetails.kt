package splice.hub.replace

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import splice.hub.handshake.BLOCKER
import splice.hub.handshake.CANDIDATE_SHARED
import splice.hub.handshake.CAPABILITIES
import splice.hub.handshake.DrainProgress
import splice.hub.handshake.Holder
import splice.hub.handshake.HolderDrain
import splice.hub.handshake.MOVED
import splice.hub.handshake.OWNER_CLAIM
import splice.hub.handshake.PHASE
import splice.hub.http.Rpc

internal class HolderCandidateLinks(
    private val known: MutableMap<String, Holder>,
    private val store: HolderReplacementStore,
    private val changed: () -> Unit,
    private val details: HolderCandidateDetails,
) {
    fun verified(holder: Holder, init: JsonObject): String? {
        val drain = candidate(holder) ?: return null
        val reason = details.verify(drain, init)
        if (reason == null) {
            val nextPhase = if (drain.phase.verifiesToReady) ReplacementPhase.CANDIDATE_READY else drain.phase
            store.put(drain.withProgress { it.copy(phase = nextPhase, blocker = null) })
        } else {
            failed(holder, reason)
        }
        return reason
    }

    fun failed(holder: Holder, words: String) {
        candidate(holder)?.let { drain ->
            store.put(drain.withProgress { it.copy(phase = drain.phase.onCandidateFailed(), blocker = words) })
        }
        holder.settle(words)
        changed()
    }

    fun oldLost(holder: Holder, generation: String?, words: String): Boolean {
        val old = old(holder, generation) ?: return false
        val nextPhase = old.phase.onOldHolderLost()
        if (nextPhase != old.phase) {
            store.put(old.withProgress { it.copy(phase = nextPhase, blocker = words) })
        }
        return true
    }

    fun candidate(holder: Holder): HolderDrain? =
        store.drains.values.firstOrNull { drain ->
            drain.candidate?.socket == holder.socket &&
                drain.candidate?.generation == holder.generation
        }

    fun seed(drain: HolderDrain) {
        drain.candidate?.let { candidate ->
            known.getOrPut(candidate.socket) { Holder(candidate.socket) }.generation = candidate.generation
        }
    }

    fun old(holder: Holder, generation: String?): HolderDrain? =
        store.drains.values.firstOrNull { it.socket == holder.socket && it.generation == generation }
}

internal class HolderCandidateDetails {
    private val phaseCodec = ReplacementPhaseCodec()
    private val keyCodec = RouteKeyCodec()

    fun capture(route: Route, holder: Holder?): Pair<HolderDrain?, String?> {
        val captured = CapturedHolder(route, holder)
        val refusal = captured.refusal()
        return if (refusal == null) captured.drain() to null else null to refusal
    }

    fun verify(drain: HolderDrain, init: JsonObject): String? = when {
        Rpc.str(init, Rpc.PROTOCOL) != drain.protocolVersion -> "the candidate changes protocolVersion"
        init[CAPABILITIES] != drain.capabilities -> "the candidate changes capabilities"
        else -> null
    }

    fun restore(store: HolderReplacementStore, saved: JsonObject?) {
        stored(saved)?.drain()?.let { restored ->
            store.put(restored)
        }
    }

    private fun stored(saved: JsonObject?): StoredDrain? = saved?.let { document ->
        StoredDrain(
            StoredHolder(
                StoredTarget(
                    Rpc.str(document, SERVER),
                    Rpc.str(document, LAUNCH),
                ),
                Rpc.str(document, SOCKET),
                Rpc.str(document, GENERATION),
                Rpc.str(document, Rpc.PROTOCOL),
                document[CAPABILITIES] as? JsonObject,
            ),
            candidate(document).replacement(),
            moved(document),
            phaseCodec.parse(Rpc.str(document, PHASE)),
            Rpc.str(document, BLOCKER),
            Rpc.str(document, OWNER_CLAIM),
        )
    }

    private fun candidate(document: JsonObject): StoredCandidateRecord = StoredCandidateRecord(
        Rpc.str(document, CANDIDATE_SOCKET),
        Rpc.str(document, CANDIDATE_TUPLE),
        Rpc.str(document, CANDIDATE_GENERATION),
        Rpc.bool(document, CANDIDATE_SHARED),
    )

    private fun moved(document: JsonObject): Set<RouteKey> =
        (document[MOVED] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(keyCodec::parse) }
            ?.toSet()
            .orEmpty()
}

private data class CapturedHolder(
    val route: Route,
    val holder: Holder?,
) {
    private val generation = route.generation?.takeIf { it == holder?.generation }
    private val init = holder?.init
    private val protocol = init?.let { Rpc.str(it, Rpc.PROTOCOL) }
    private val capabilities = init?.get(CAPABILITIES) as? JsonObject

    fun refusal(): String? = when {
        holder?.ready != true || holder.link == null -> "${route.server} has no live retained holder for this target"
        generation == null -> "${route.server} has no exact owner generation for this target"
        init == null -> "${route.server} has no retained initialize result"
        protocol == null -> "${route.server} did not report protocolVersion"
        protocol !in Rpc.VERSIONS -> "${route.server} reported unsupported protocolVersion $protocol"
        capabilities == null -> "${route.server} did not report initialize capabilities"
        else -> null
    }

    fun drain(): HolderDrain = HolderDrain(
        RouteKey(route.server, route.launch),
        requireNotNull(holder).socket,
        requireNotNull(generation),
        requireNotNull(protocol),
        requireNotNull(capabilities),
    )
}

private data class StoredDrain(
    val holder: StoredHolder,
    val candidate: ReplacementCandidate?,
    val moved: Set<RouteKey>,
    val phase: ReplacementPhase,
    val blocker: String?,
    val ownerClaim: String?,
) {
    fun drain(): HolderDrain? = holder.drain()?.copy(
        progress = DrainProgress(
            candidate = candidate,
            ownerClaim = ownerClaim,
            moved = moved,
            phase = phase,
            blocker = blocker,
        ),
    )
}

private data class StoredHolder(
    val target: StoredTarget,
    val socket: String?,
    val generation: String?,
    val protocol: String?,
    val capabilities: JsonObject?,
) {
    fun drain(): HolderDrain? = if (complete()) {
        HolderDrain(
            RouteKey(requireNotNull(target.server), requireNotNull(target.launch)),
            requireNotNull(socket),
            requireNotNull(generation),
            requireNotNull(protocol),
            requireNotNull(capabilities),
        )
    } else {
        null
    }

    private fun complete(): Boolean {
        val hasTarget = target.server != null && target.launch != null
        val hasHolder = socket != null && generation != null
        val hasContract = protocol != null && capabilities != null
        return hasTarget && hasHolder && hasContract
    }
}

private data class StoredTarget(
    val server: String?,
    val launch: String?,
)

private data class StoredCandidateRecord(
    val socket: String?,
    val tuple: String?,
    val generation: String?,
    val shared: Boolean?,
) {
    fun replacement(): ReplacementCandidate? = if (complete()) {
        ReplacementCandidate(
            requireNotNull(socket),
            requireNotNull(tuple),
            requireNotNull(generation),
            requireNotNull(shared),
        )
    } else {
        null
    }

    private fun complete(): Boolean {
        val hasIdentity = socket != null && tuple != null
        return hasIdentity && generation != null && shared != null
    }
}
