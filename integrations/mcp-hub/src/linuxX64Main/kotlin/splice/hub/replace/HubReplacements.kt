package splice.hub.replace

import kotlinx.serialization.json.JsonObject
import splice.hub.handshake.HolderDrain
import splice.hub.handshake.Holders
import splice.hub.io.Clock
import splice.hub.lifecycle.Timers
import splice.hub.relay.Relay

internal class HubReplacements(
    private val routes: Routes,
    private val holders: Holders,
    private val relay: Relay,
    private val timers: Timers,
    private val clock: Clock,
) {
    private val ownerPins = HubOwnerPins(routes, holders, ::reconcile)
    private val recoveryContext: ReplacementRecoveryContext =
        ReplacementRecoveryContext(routes, holders, relay, timers, clock)
    private val replay: ReplacementReplay = ReplacementReplay(
        routes,
        holders,
        relay,
        { timers.at(clock.now() + CANDIDATE_REPLAY_RETRY) { recovery.reconcile() } },
        { route -> recovery.retry(route) },
        { route -> completed(route, holders.replacements.completions::rolledBack) },
    )
    private val recovery: ReplacementRecovery = ReplacementRecovery(
        recoveryContext,
        replay,
        ownerPins::ready,
        ::replayRetirement,
    )

    fun pause(server: String, launch: String, done: (String?) -> Unit) {
        val route = routes.byKey(RouteKey(server, launch))
            ?: return done("no retained route for $server and launch '$launch'")
        ownerPins.pause(route, done)
    }

    fun replace(server: String, launch: String, done: (String?) -> Unit) {
        val route = routes.byKey(RouteKey(server, launch))
            ?: return done("no retained route for $server and launch '$launch'")
        val candidateReady = holders.replacements.candidates.ready(route).isNotEmpty()
        val retirementPending = holders.replacements.retirements.pending(route) != null
        if (candidateReady || retirementPending) {
            done(null)
            return
        }
        val drain = holders.replacements.candidates.drain(server, launch)?.takeIf(ownerPins::ready)
            ?: return done("this target has no owner-confirmed replacement drain")
        val oldSocket = drain.socket
        val oldGeneration = drain.generation
        routes.replacements.start(route, oldSocket, oldGeneration) { candidate, failure ->
            if (failure != null || candidate == null) {
                val words = failure ?: "the daemon returned no candidate"
                holders.replacements.candidates.candidateBlocked(route, words)
                return@start done(words)
            }
            done(
                holders.replacements.candidates.startCandidate(
                    route,
                    candidate,
                    holders.links::connectCandidate,
                ),
            )
        }
    }

    fun resume(server: String, launch: String, done: (String?) -> Unit) {
        val route = routes.byKey(RouteKey(server, launch))
            ?: return done("no retained route for $server and launch '$launch'")
        ownerPins.resume(route, done)
    }

    fun status(server: String, launch: String): JsonObject? {
        val drain = holders.replacements.candidates.drain(server, launch) ?: return null
        return holders.replacements.views.status(
            server,
            launch,
            relay.inFlight(drain.socket),
            relay.attachedClients(server, launch),
        )
    }

    fun finish() {
        ownerPins.maintain(holders.replacements.all())
        cutOverReadyCandidates()
        retireOldCandidates()
        rollBackLostCandidates()
        reconcileUnknownRetirements()
        holders.prune()
    }

    fun reconcile() {
        recovery.reconcile()
        finish()
    }

    /** Drops the routes of ended launches that no [bound] session, replacement drain, retained call or waiting
     *  initialize still needs. */
    fun pruneRoutes(bound: Set<RouteKey>) {
        val drained = holders.replacements.all().flatMap { it.moved + it.key() }
        routes.prune(bound + drained + ownerPins.asking, relay.busy + holders.awaited)
    }

    private fun replayRetirement(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        val holder = holders.remember(drain.socket)
        val quiet = relay.inFlight(drain.socket) == 0 && holder.link?.hasPendingOutput() != true
        if (!quiet || !fenceForRetirement(route, drain)) {
            timers.at(clock.now() + RETIRE_RETRY) { retryRetirement(route) }
            return
        }
        routes.replacements.retire(route, drain, candidate) { failure ->
            if (failure == null) {
                completed(route, holders.replacements.completions::retired)
            } else {
                holders.replacements.retirements.blocked(route, failure)
                timers.at(clock.now() + RETIRE_RETRY) { retryRetirement(route) }
            }
        }
    }

    private fun fenceForRetirement(route: Route, drain: HolderDrain): Boolean =
        when (holders.replacements.fence(drain)) {
            CheckpointOutcome.COMMITTED -> true
            CheckpointOutcome.NOT_COMMITTED -> {
                holders.replacements.retirements.blocked(
                    route,
                    "the front could not durably close old-holder admission",
                )
                false
            }
            CheckpointOutcome.UNKNOWN -> {
                holders.replacements.retirements.blocked(
                    route,
                    "closing old-holder admission had an unknown checkpoint outcome",
                )
                false
            }
        }

    /** A claimed retirement stays with its owner even after the front can no longer reach its candidate. */
    private fun retryRetirement(route: Route) {
        val drain = holders.replacements.candidates.drain(route.server, route.launch)
            ?.takeIf { relay.inFlight(it.socket) == 0 } ?: return
        val claimed = if (drain.phase == ReplacementPhase.RETIRING) {
            drain
        } else {
            holders.replacements.retirements.retry(route) ?: return
        }
        val candidate = claimed.candidate ?: return
        replayRetirement(route, claimed, candidate)
    }

    private fun completed(route: Route, complete: (Route) -> CheckpointOutcome) {
        when (complete(route)) {
            CheckpointOutcome.COMMITTED -> holders.prune()
            CheckpointOutcome.NOT_COMMITTED,
            CheckpointOutcome.UNKNOWN,
            -> timers.at(clock.now() + RETIRE_RETRY) { completed(route, complete) }
        }
    }

    private fun cutOverReadyCandidates() {
        holders.replacements.candidates.ready().forEach { drain ->
            if (!ownerPins.ready(drain)) return@forEach
            val route = routes.byKey(drain.key()) ?: return@forEach
            val candidate = drain.candidate ?: return@forEach
            if (!holders.replacements.candidateLive(candidate) || relay.inFlight(drain.socket) != 0) return@forEach
            val claimed = holders.replacements.candidates.claimCandidate(route) ?: return@forEach
            replay.commit(route, drain, claimed)
        }
    }

    private fun retireOldCandidates() {
        holders.replacements.retirements.candidates().forEach { drain ->
            if (!ownerPins.ready(drain)) return@forEach
            val route = routes.byKey(drain.key()) ?: return@forEach
            val candidate = drain.candidate ?: return@forEach
            if (relay.inFlight(drain.socket) != 0) return@forEach
            val claimed = holders.replacements.retirements.claim(route, holders.replacements::candidateLive)
                ?: return@forEach
            replayRetirement(route, claimed, candidate)
        }
    }

    /** An unknown retirement is reconciled through the durable owner, never converted into candidate rollback. */
    private fun reconcileUnknownRetirements() {
        holders.replacements.retirements.unknowns().forEach { drain ->
            routes.byKey(drain.key())?.let(::retryRetirement)
        }
    }

    private fun rollBackLostCandidates() {
        holders.replacements.retirements.rollbacks().forEach { drain ->
            val route = routes.byKey(drain.key()) ?: return@forEach
            val claimed = holders.replacements.retirements.claimRollback(route)
            if (claimed == null) {
                holders.replacements.retirements.rollbackUnknown(
                    route,
                    "the routed replacement has no exact moved-route record",
                )
                recovery.retry(route)
                return@forEach
            }
            claimed.candidate?.let { replay.rollback(route, claimed, it) }
        }
    }
}

private data class ReplacementRecoveryContext(
    val routes: Routes,
    val holders: Holders,
    val relay: Relay,
    val timers: Timers,
    val clock: Clock,
)

/** Restores a paused replacement only after the daemon-named candidate generation reconnects. */
private class ReplacementRecovery(
    private val context: ReplacementRecoveryContext,
    private val replay: ReplacementReplay,
    private val pinned: (HolderDrain) -> Boolean,
    private val replayRetirement: (Route, HolderDrain, ReplacementCandidate) -> Unit,
) {
    fun reconcile() = context.holders.replacements.all().forEach(::recover)

    fun retry(route: Route) {
        context.timers.at(context.clock.now() + CANDIDATE_REPLAY_RETRY) {
            context.routes.byKey(route.key())?.let { reconcile() }
        }
    }

    private fun recover(drain: HolderDrain) {
        val route = context.routes.byKey(drain.key()) ?: return
        reconcileOld(drain)
        val candidate = drain.candidate ?: return
        when (drain.phase) {
            ReplacementPhase.ROLLING_BACK -> {
                context.holders.replacements.retirements.rollbackUnknown(
                    route,
                    "the replacement rollback outcome needs its candidate's exact exit",
                )
                confirmCandidateExit(candidate)
            }
            ReplacementPhase.ROLLBACK_UNKNOWN -> confirmCandidateExit(candidate)
            ReplacementPhase.RETIRING,
            ReplacementPhase.RETIRE_BLOCKED,
            ReplacementPhase.RETIRE_UNKNOWN,
            -> replayRetirement(route, drain, candidate)
            ReplacementPhase.PAUSED,
            ReplacementPhase.CANDIDATE_STARTING,
            ReplacementPhase.CANDIDATE_READY,
            ReplacementPhase.CANDIDATE_BLOCKED,
            ReplacementPhase.COMMITTING,
            ReplacementPhase.ROUTED,
            ReplacementPhase.ROLLBACK_PENDING,
            ReplacementPhase.OLD_HOLDER_LOST,
            ReplacementPhase.UNPINNING,
            -> recoverPinned(route, drain, candidate)
        }
    }

    private fun confirmCandidateExit(candidate: ReplacementCandidate) {
        context.routes.replacements.confirmExit(candidate.socket, candidate.generation, { true }) {
            context.holders.replacements.retirements.oldExited(candidate.socket, candidate.generation)
        }
    }

    private fun reconcileOld(drain: HolderDrain) {
        val holder = context.holders.remember(drain.socket)
        context.routes.replacements.confirmExit(
            drain.socket,
            drain.generation,
            {
                context.holders.links.reconnect(holder, drain.generation)
                true
            },
        ) {
            context.relay.exited(holder, drain.generation)
            context.holders.replacements.retirements.oldExited(drain.socket, drain.generation)
        }
    }

    private fun recoverPinned(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        if (!pinned(drain)) return
        if (drain.phase.reconnectsOnRecovery && !connected(candidate, drain.phase)) return
        dispatch(route, drain, candidate)
    }

    private fun dispatch(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        when (drain.phase) {
            ReplacementPhase.COMMITTING -> replay.commit(route, drain, candidate)
            ReplacementPhase.RETIRING,
            ReplacementPhase.RETIRE_BLOCKED,
            -> replayRetirement(route, drain, candidate)
            ReplacementPhase.ROLLING_BACK -> context.holders.replacements.retirements.rollbackUnknown(
                route,
                "the replacement rollback outcome needs its candidate's exact exit",
            )
            ReplacementPhase.PAUSED,
            ReplacementPhase.CANDIDATE_STARTING,
            ReplacementPhase.CANDIDATE_READY,
            ReplacementPhase.CANDIDATE_BLOCKED,
            ReplacementPhase.ROUTED,
            ReplacementPhase.ROLLBACK_PENDING,
            ReplacementPhase.RETIRE_UNKNOWN,
            ReplacementPhase.ROLLBACK_UNKNOWN,
            ReplacementPhase.OLD_HOLDER_LOST,
            ReplacementPhase.UNPINNING,
            -> Unit
        }
    }

    private fun connected(candidate: ReplacementCandidate, phase: ReplacementPhase): Boolean {
        val connected = context.holders.replacements.reconnectCandidate(
            candidate,
            context.holders.links::connectCandidate,
        )
        if (connected) return true
        if (phase.replaysAfterReconnect) context.timers.at(context.clock.now() + CANDIDATE_REPLAY_RETRY, ::reconcile)
        return false
    }
}

private const val RETIRE_RETRY = 250L
private const val CANDIDATE_REPLAY_RETRY = 250L
