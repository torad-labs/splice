package splice.hub.replace

import splice.hub.handshake.Holder
import splice.hub.handshake.HolderDrain
import splice.hub.http.HolderLink

internal class HolderReplacementStore {
    val drains = HashMap<RouteKey, HolderDrain>()

    fun all(): List<HolderDrain> = drains.values.toList()

    fun put(drain: HolderDrain) {
        drains[drain.key()] = drain
    }

    fun with(drain: HolderDrain): Map<RouteKey, HolderDrain> = drains + (drain.key() to drain)

    fun without(key: RouteKey): Map<RouteKey, HolderDrain> = drains - key

    fun replaceAll(next: Map<RouteKey, HolderDrain>) {
        drains.clear()
        drains.putAll(next)
    }
}

/** Computes a complete proposed checkpoint, persists it atomically, and swaps live state only on COMMITTED. */
internal class ReplacementCheckpointer(
    private val known: MutableMap<String, Holder>,
    private val store: HolderReplacementStore,
    private val applyRoutes: (Map<RouteKey, RoutePatch>) -> Unit,
    private val changed: () -> Unit,
    private val persist: (ReplacementCheckpointProposal) -> CheckpointOutcome,
) {
    fun commit(
        nextDrains: Map<RouteKey, HolderDrain> = store.drains,
        holderPatches: Map<String, HolderReplacementPatch> = emptyMap(),
        routePatches: Map<RouteKey, RoutePatch> = emptyMap(),
        onCommitted: () -> Unit = {},
    ): CheckpointOutcome {
        val proposal = ReplacementCheckpointProposal(nextDrains, holderPatches, routePatches)
        return when (persist(proposal)) {
            CheckpointOutcome.COMMITTED -> {
                if (nextDrains !== store.drains) store.replaceAll(nextDrains)
                applyHolders(holderPatches)
                if (routePatches.isNotEmpty()) applyRoutes(routePatches)
                onCommitted()
                changed()
                CheckpointOutcome.COMMITTED
            }
            CheckpointOutcome.NOT_COMMITTED -> CheckpointOutcome.NOT_COMMITTED
            CheckpointOutcome.UNKNOWN -> CheckpointOutcome.UNKNOWN
        }
    }

    private fun applyHolders(patches: Map<String, HolderReplacementPatch>) {
        patches.forEach { (socket, patch) ->
            val holder = known.getOrPut(socket) { Holder(socket) }
            holder.generation = patch.generation
            holder.retirementFence = patch.retirementFence
            holder.exitConfirmedGeneration = patch.exitConfirmedGeneration
        }
    }
}

internal class HolderReplacements(
    private val known: MutableMap<String, Holder>,
    applyRoutes: (Map<RouteKey, RoutePatch>) -> Unit,
    changed: () -> Unit,
    persist: (ReplacementCheckpointProposal) -> CheckpointOutcome,
) {
    private val store = HolderReplacementStore()
    private val details = HolderCandidateDetails()
    private val checkpointer = ReplacementCheckpointer(known, store, applyRoutes, changed, persist)

    private data class RollbackRelease(
        val old: Holder?,
        val candidate: ReplacementCandidate?,
        val exited: Holder?,
        val held: Boolean,
        val oldGeneration: String,
        val link: HolderLink?,
    )

    val links = HolderCandidateLinks(known, store, changed, details)
    private val preparation = HolderCandidatePreparation(known, store, details, checkpointer)
    val admissions = HolderAdmissions(store)
    val views = HolderDrainViews(store, details)
    val candidates = HolderCandidates(store, checkpointer, preparation, details)
    val completions = HolderReplacementCompletion(known, store, checkpointer)
    val retirements = HolderRetirements(store, checkpointer, preparation)

    fun all(): List<HolderDrain> = store.all()

    fun owns(holder: Holder, generation: String): Boolean =
        links.candidate(holder) != null || links.old(holder, generation) != null

    fun reconnectCandidate(candidate: ReplacementCandidate, connect: (Holder) -> Unit): Boolean =
        preparation.reconnect(candidate, connect)

    fun candidateLive(candidate: ReplacementCandidate): Boolean = preparation.current(candidate)

    fun fence(drain: HolderDrain): CheckpointOutcome {
        val holder = known[drain.socket]
        val existingGeneration = holder?.generation
        if (existingGeneration != null && existingGeneration != drain.generation) {
            return CheckpointOutcome.NOT_COMMITTED
        }
        val link = holder?.link
        link?.seal()
        val patch = HolderReplacementPatch(
            socket = drain.socket,
            generation = drain.generation,
            retirementFence = drain.generation,
            exitConfirmedGeneration = holder?.exitConfirmedGeneration,
        )
        val outcome = checkpointer.commit(holderPatches = mapOf(drain.socket to patch))
        if (outcome == CheckpointOutcome.NOT_COMMITTED && holder?.link === link) {
            link?.unseal()
        }
        return outcome
    }

    /** A confirmed rollback reopens the old holder and marks only the exact candidate generation exited. */
    fun unfence(
        drain: HolderDrain,
        routePatches: Map<RouteKey, RoutePatch> = emptyMap(),
    ): CheckpointOutcome {
        val release = rollbackRelease(drain)
        if (release == null && routePatches.isEmpty()) return CheckpointOutcome.COMMITTED
        val patches = release?.let(::rollbackPatches).orEmpty()
        return checkpointer.commit(
            holderPatches = patches,
            routePatches = routePatches,
            onCommitted = { if (release?.held == true) unseal(release) },
        )
    }

    private fun rollbackPatches(release: RollbackRelease): Map<String, HolderReplacementPatch> {
        val patches = LinkedHashMap<String, HolderReplacementPatch>()
        val old = release.old
        if (release.held && old != null) {
            patches[old.socket] = HolderReplacementPatch(
                socket = old.socket,
                generation = old.generation,
                retirementFence = null,
                exitConfirmedGeneration = old.exitConfirmedGeneration,
            )
        }
        val exited = release.exited
        val candidateGen = release.candidate?.generation
        if (exited != null && candidateGen != null) {
            val base = patches[exited.socket]
            patches[exited.socket] = HolderReplacementPatch(
                socket = exited.socket,
                generation = base?.generation ?: exited.generation,
                retirementFence = base?.retirementFence ?: exited.retirementFence,
                exitConfirmedGeneration = candidateGen,
            )
        }
        return patches
    }

    private fun rollbackRelease(drain: HolderDrain): RollbackRelease? {
        val old = known[drain.socket]
        val held = old?.generation == drain.generation && old.retirementFence == drain.generation
        val candidate = drain.candidate?.takeIf { drain.phase == ReplacementPhase.ROLLING_BACK }
        val exited = candidate?.let { selected ->
            known[selected.socket]?.takeIf { holder -> holder.generation == selected.generation }
        }
        return RollbackRelease(old, candidate, exited, held, drain.generation, old?.link)
            .takeIf { held || exited != null }
    }

    private fun unseal(release: RollbackRelease) {
        val old = release.old ?: return
        if (old.link === release.link && old.generation == release.oldGeneration) release.link?.unseal()
    }
}

internal class HolderCandidates(
    private val store: HolderReplacementStore,
    private val checkpointer: ReplacementCheckpointer,
    private val preparation: HolderCandidatePreparation,
    private val details: HolderCandidateDetails,
) {
    fun drain(server: String, launch: String): HolderDrain? = store.drains[RouteKey(server, launch)]

    /** Stops new server calls only after the old-generation owner claim and drain are durable together. */
    fun pause(route: Route, holder: Holder?, ownerClaim: String?): String? {
        val existing = store.drains[route.key()]
        if (existing != null) return priorReplacement(existing)
        val captured = details.capture(route, holder)
        val refusal = captured.second
        if (refusal != null) return refusal
        val drain = requireNotNull(captured.first).withProgress { it.copy(ownerClaim = ownerClaim) }
        return when (checkpointer.commit(nextDrains = store.with(drain))) {
            CheckpointOutcome.COMMITTED -> null
            CheckpointOutcome.NOT_COMMITTED -> "the front could not durably retain the replacement drain"
            CheckpointOutcome.UNKNOWN -> "the replacement drain checkpoint outcome is unknown"
        }
    }

    /** Attaches the pin acquired before a legacy drain was restored, before any later transition can use it. */
    fun adoptClaim(route: Route, claim: String): HolderDrain? {
        val drain = store.drains[route.key()] ?: return null
        if (drain.ownerClaim == claim) return drain
        val next = drain.withProgress { it.copy(ownerClaim = claim) }
        return next.takeIf { checkpointer.commit(nextDrains = store.with(next)) == CheckpointOutcome.COMMITTED }
    }

    /** Connects and handshakes the candidate, while the old holder continues holding the bound sessions. */
    fun startCandidate(route: Route, candidate: ReplacementCandidate, connect: (Holder) -> Unit): String? {
        val drain = store.drains[route.key()] ?: return "this target is not paused for replacement"
        val refusal = preparation.refusal(drain, route, candidate)
        return refusal ?: preparation.prepare(drain, candidate, connect)
    }

    fun ready(route: Route? = null): List<HolderDrain> = store.drains.values.filter { drain ->
        val matchesRoute = route == null || drain.key() == route.key()
        drain.phase == ReplacementPhase.CANDIDATE_READY && drain.candidate != null && matchesRoute
    }

    fun claimCandidate(route: Route): ReplacementCandidate? {
        val drain = ready(route).firstOrNull() ?: return null
        val next = drain.withProgress { it.copy(phase = ReplacementPhase.COMMITTING) }
        val outcome = checkpointer.commit(nextDrains = store.with(next))
        return drain.candidate.takeIf { outcome == CheckpointOutcome.COMMITTED }
    }

    fun candidateBlocked(route: Route, words: String): CheckpointOutcome {
        val drain = store.drains[route.key()] ?: return CheckpointOutcome.NOT_COMMITTED
        val next = drain.withProgress { it.copy(phase = ReplacementPhase.CANDIDATE_BLOCKED, blocker = words) }
        return checkpointer.commit(nextDrains = store.with(next))
    }

    fun canRoute(route: Route, candidate: ReplacementCandidate): Boolean =
        store.drains[route.key()]?.let { drain ->
            drain.phase == ReplacementPhase.COMMITTING &&
                drain.candidate == candidate &&
                preparation.current(candidate)
        } == true

    fun routed(
        route: Route,
        candidate: ReplacementCandidate,
        routePatches: Map<RouteKey, RoutePatch>,
    ): CheckpointOutcome {
        val drain = store.drains[route.key()]
            ?.takeIf { it.phase == ReplacementPhase.COMMITTING && it.candidate == candidate }
            ?: return CheckpointOutcome.NOT_COMMITTED
        val next = drain.withProgress {
            it.copy(
                moved = routePatches.keys.toSet(),
                phase = ReplacementPhase.ROUTED,
                blocker = null,
            )
        }
        return checkpointer.commit(nextDrains = store.with(next), routePatches = routePatches)
    }

    /** Keeps admissions paused while the persisted old-generation pin is released asynchronously. */
    fun beginResume(route: Route): HolderDrain? {
        val drain = store.drains[route.key()]?.takeIf { it.phase.resumable } ?: return null
        val next = drain.withProgress { it.copy(phase = ReplacementPhase.UNPINNING) }
        return next.takeIf { checkpointer.commit(nextDrains = store.with(next)) == CheckpointOutcome.COMMITTED }
    }

    /** Deletes a released drain only after the deletion itself is durable. */
    fun finishResume(route: Route): CheckpointOutcome {
        store.drains[route.key()]?.takeIf { it.phase == ReplacementPhase.UNPINNING }
            ?: return CheckpointOutcome.NOT_COMMITTED
        return checkpointer.commit(nextDrains = store.without(route.key()))
    }

    private fun priorReplacement(drain: HolderDrain): String? =
        if (drain.phase.pausesAdmission) {
            null
        } else {
            "the previous replacement still needs its old holder retired: ${drain.blocker ?: "no owner result"}"
        }
}

internal class HolderAdmissions(private val store: HolderReplacementStore) {
    fun paused(route: Route): Boolean =
        store.drains.values.any { drain -> drain.phase.pausesAdmission && captures(drain, route) }

    private fun captures(drain: HolderDrain, route: Route): Boolean {
        val sameSocket = route.socket == drain.socket || drain.candidate?.socket == route.socket
        val sameTarget = drain.server == route.server && drain.launch == route.launch
        return route.key() in drain.moved || sameSocket || sameTarget
    }
}

internal class HolderCandidatePreparation(
    private val known: MutableMap<String, Holder>,
    private val store: HolderReplacementStore,
    private val details: HolderCandidateDetails,
    private val checkpointer: ReplacementCheckpointer,
) {
    fun refusal(drain: HolderDrain, route: Route, candidate: ReplacementCandidate): String? = when {
        !drain.phase.acceptsCandidateStart -> "this target has already moved to its candidate"
        candidate.shared != route.shared -> "the candidate changes this target's session routing"
        drain.candidate != null && drain.candidate != candidate ->
            "a different candidate already holds this replacement drain"
        else -> null
    }

    fun prepare(
        drain: HolderDrain,
        candidate: ReplacementCandidate,
        connect: (Holder) -> Unit,
    ): String? {
        val holder = known.getOrPut(candidate.socket) { Holder(candidate.socket) }
        if (holder.generation != candidate.generation) holder.resetGeneration(candidate.generation)
        val init = if (holder.ready) holder.init else null
        return when {
            init != null -> verifyReady(drain, candidate, holder, init)
            holder.connecting && drain.candidate == candidate -> null
            else -> startConnecting(drain, candidate, holder, connect)
        }
    }

    private fun startConnecting(
        drain: HolderDrain,
        candidate: ReplacementCandidate,
        holder: Holder,
        connect: (Holder) -> Unit,
    ): String? {
        val next = drain.withProgress {
            it.copy(
                candidate = candidate,
                blocker = null,
                phase = ReplacementPhase.CANDIDATE_STARTING,
            )
        }
        val outcome = checkpointer.commit(
            nextDrains = store.with(next),
            onCommitted = {
                if (!holder.connecting) {
                    holder.connecting = true
                    connect(holder)
                }
            },
        )
        return when (outcome) {
            CheckpointOutcome.COMMITTED -> null
            CheckpointOutcome.NOT_COMMITTED -> "the front could not durably retain the candidate start"
            CheckpointOutcome.UNKNOWN -> "the candidate start checkpoint outcome is unknown"
        }
    }

    private fun verifyReady(
        drain: HolderDrain,
        candidate: ReplacementCandidate,
        holder: Holder,
        init: kotlinx.serialization.json.JsonObject,
    ): String? {
        val reason = details.verify(drain, init)
        return if (reason == null) {
            val nextPhase = if (drain.phase.verifiesToReady) ReplacementPhase.CANDIDATE_READY else drain.phase
            val next = drain.withProgress { it.copy(candidate = candidate, blocker = null, phase = nextPhase) }
            when (checkpointer.commit(nextDrains = store.with(next))) {
                CheckpointOutcome.COMMITTED -> null
                CheckpointOutcome.NOT_COMMITTED -> "the front could not durably retain the candidate verification"
                CheckpointOutcome.UNKNOWN -> "the candidate verification checkpoint outcome is unknown"
            }
        } else {
            val next = drain.withProgress {
                it.copy(candidate = candidate, phase = drain.phase.onCandidateFailed(), blocker = reason)
            }
            checkpointer.commit(nextDrains = store.with(next))
            holder.settle(reason)
            reason
        }
    }

    fun reconnect(candidate: ReplacementCandidate, connect: (Holder) -> Unit): Boolean {
        val holder = known.getOrPut(candidate.socket) { Holder(candidate.socket) }
        if (holder.generation != candidate.generation) holder.resetGeneration(candidate.generation)
        if (current(candidate)) return true
        if (holder.connecting) return false
        holder.connecting = true
        connect(holder)
        return current(candidate)
    }

    fun current(candidate: ReplacementCandidate): Boolean = known[candidate.socket]?.let { holder ->
        val attached = holder.ready && holder.link != null
        val matchedGeneration = holder.generation == candidate.generation &&
            holder.attestedGeneration == candidate.generation
        attached && matchedGeneration
    } == true
}

internal class HolderReplacementCompletion(
    private val known: MutableMap<String, Holder>,
    private val store: HolderReplacementStore,
    private val checkpointer: ReplacementCheckpointer,
) {
    /** The daemon confirmed the old exact generation exited, so its terminal retirement can release it. */
    fun retired(route: Route): CheckpointOutcome {
        val drain = store.drains[route.key()]?.takeIf { it.phase == ReplacementPhase.RETIRING }
            ?: return CheckpointOutcome.NOT_COMMITTED
        val exited = known[drain.socket]?.takeIf { holder -> holder.generation == drain.generation }
        val patches = exited?.let { holder ->
            val nextFence = if (holder.retirementFence == drain.generation) null else holder.retirementFence
            mapOf(
                holder.socket to HolderReplacementPatch(
                    socket = holder.socket,
                    generation = holder.generation,
                    retirementFence = nextFence,
                    exitConfirmedGeneration = drain.generation,
                ),
            )
        }.orEmpty()
        return checkpointer.commit(nextDrains = store.without(route.key()), holderPatches = patches)
    }

    /** The daemon confirmed rollback with the old generation live, so this removes no old exit ownership. */
    fun rolledBack(route: Route): CheckpointOutcome {
        store.drains[route.key()]?.takeIf { it.phase == ReplacementPhase.ROLLING_BACK }
            ?: return CheckpointOutcome.NOT_COMMITTED
        return checkpointer.commit(nextDrains = store.without(route.key()))
    }
}

internal class HolderRetirements(
    private val store: HolderReplacementStore,
    private val checkpointer: ReplacementCheckpointer,
    private val preparation: HolderCandidatePreparation,
) {
    fun candidates(): List<HolderDrain> =
        store.drains.values.filter { it.phase == ReplacementPhase.ROUTED && it.candidate != null }

    fun claim(route: Route, candidateLive: (ReplacementCandidate) -> Boolean): HolderDrain? {
        val drain = store.drains[route.key()]?.takeIf { candidate ->
            candidate.phase == ReplacementPhase.ROUTED &&
                candidate.ownerClaim != null &&
                candidate.candidate?.let(candidateLive) == true
        } ?: return null
        return claimed(drain)
    }

    /** Re-enters an owner-confirmed retirement only after the caller rechecked the old generation's ledger. */
    fun retry(route: Route): HolderDrain? =
        store.drains[route.key()]
            ?.takeIf { drain ->
                drain.phase.retriesRetirement && drain.ownerClaim != null && drain.candidate != null
            }
            ?.let(::claimed)

    private fun claimed(drain: HolderDrain): HolderDrain? {
        val next = drain.withProgress { it.copy(phase = ReplacementPhase.RETIRING) }
        return next.takeIf { checkpointer.commit(nextDrains = store.with(next)) == CheckpointOutcome.COMMITTED }
    }

    fun unknowns(): List<HolderDrain> =
        store.drains.values.filter { it.phase == ReplacementPhase.RETIRE_UNKNOWN && it.candidate != null }

    fun rollbacks(): List<HolderDrain> =
        store.drains.values.filter { it.phase == ReplacementPhase.ROLLBACK_PENDING && it.candidate != null }

    fun claimRollback(route: Route): HolderDrain? {
        val drain = store.drains[route.key()]?.takeIf {
            it.phase == ReplacementPhase.ROLLBACK_PENDING && it.candidate != null && it.moved.isNotEmpty()
        } ?: return null
        val next = drain.withProgress { it.copy(phase = ReplacementPhase.ROLLING_BACK) }
        return next.takeIf { checkpointer.commit(nextDrains = store.with(next)) == CheckpointOutcome.COMMITTED }
    }

    /** A rollback whose outcome is unknown remains distinct from a retirement that the daemon owns. */
    fun rollbackUnknown(route: Route, words: String): CheckpointOutcome {
        val drain = store.drains[route.key()] ?: return CheckpointOutcome.NOT_COMMITTED
        return transition(drain, ReplacementPhase.ROLLBACK_UNKNOWN, words)
    }

    fun blocked(route: Route, words: String): CheckpointOutcome {
        val drain = store.drains[route.key()]?.takeIf { it.phase == ReplacementPhase.RETIRING }
            ?: return CheckpointOutcome.NOT_COMMITTED
        return transition(drain, ReplacementPhase.RETIRE_BLOCKED, words)
    }

    /** Exact exit evidence releases old loss and a rollback whose candidate was confirmed gone. */
    fun oldExited(socket: String, generation: String) {
        releaseOldLost(socket, generation)
        releaseRollbackUnknown(socket, generation)
    }

    private fun releaseOldLost(socket: String, generation: String) {
        store.drains.values
            .filter { drain ->
                val sameOld = drain.socket == socket && drain.generation == generation
                sameOld && drain.phase == ReplacementPhase.OLD_HOLDER_LOST
            }
            .toList()
            .forEach { drain ->
                val candidate = drain.candidate
                val nextPhase = when {
                    candidate == null -> ReplacementPhase.PAUSED
                    preparation.current(candidate) -> ReplacementPhase.CANDIDATE_READY
                    else -> ReplacementPhase.CANDIDATE_STARTING
                }
                transition(drain, nextPhase, null)
            }
    }

    private fun releaseRollbackUnknown(socket: String, generation: String) {
        store.drains.values
            .filter { drain ->
                val sameCandidate = drain.candidate?.socket == socket && drain.candidate?.generation == generation
                sameCandidate && drain.phase == ReplacementPhase.ROLLBACK_UNKNOWN
            }
            .toList()
            .forEach { drain -> transition(drain, ReplacementPhase.ROLLBACK_PENDING, null) }
    }

    private fun transition(drain: HolderDrain, phase: ReplacementPhase, blocker: String?): CheckpointOutcome {
        val next = drain.withProgress { it.copy(phase = phase, blocker = blocker) }
        return checkpointer.commit(nextDrains = store.with(next))
    }

    fun pending(route: Route): HolderDrain? =
        store.drains[route.key()]?.takeIf { it.phase == ReplacementPhase.RETIRE_BLOCKED && it.candidate != null }
}
