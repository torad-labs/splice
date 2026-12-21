package splice.hub.replace

import splice.hub.handshake.HolderDrain
import splice.hub.handshake.Holders
import splice.hub.relay.Relay

/** Replays persisted routing transitions against the daemon's durable replacement decision. */
internal class ReplacementReplay(
    private val routes: Routes,
    private val holders: Holders,
    private val relay: Relay,
    private val retryCommit: (Route) -> Unit,
    private val retryRollback: (Route) -> Unit,
    private val rolledBack: (Route) -> Unit,
) {
    fun commit(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        routes.replacements.commit(route, drain.socket, drain.generation, candidate) { failure ->
            if (relay.inFlight(drain.socket) != 0) {
                holders.replacements.candidates.candidateBlocked(
                    route,
                    "the old holder acquired work during validation; retry after those exchanges settle",
                )
                return@commit
            }
            val routesMatch = holders.replacements.candidates.canRoute(route, candidate)
            if (failure != null || !routesMatch) {
                holders.replacements.candidates.candidateBlocked(
                    route,
                    failure ?: "the candidate was no longer live when cutover was confirmed",
                )
            } else {
                val planned = routes.replacements.planReplace(route, drain.socket, drain.generation, candidate)
                if (planned == null) {
                    holders.replacements.candidates.candidateBlocked(
                        route,
                        "the target changed before its candidate could take the settled route",
                    )
                } else {
                    when (holders.replacements.candidates.routed(route, candidate, planned)) {
                        CheckpointOutcome.COMMITTED -> Unit
                        CheckpointOutcome.NOT_COMMITTED,
                        CheckpointOutcome.UNKNOWN,
                        -> retryCommit(route)
                    }
                }
            }
        }
    }

    fun rollback(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        routes.replacements.rollback(route, drain, candidate) { failure ->
            if (failure != null) {
                rollbackUnknown(route, failure)
            } else {
                val planned = routes.replacements.planRestore(drain.moved, drain.socket, drain.generation, candidate)
                if (planned == null) {
                    rollbackUnknown(route, "the restored routes no longer match the dead candidate generation")
                } else {
                    when (holders.replacements.unfence(drain, planned)) {
                        CheckpointOutcome.COMMITTED -> rolledBack(route)
                        CheckpointOutcome.NOT_COMMITTED ->
                            rollbackUnknown(route, "the front could not durably reopen old-holder admission")
                        CheckpointOutcome.UNKNOWN ->
                            rollbackUnknown(route, "reopening old-holder admission had an unknown checkpoint outcome")
                    }
                }
            }
        }
    }

    private fun rollbackUnknown(route: Route, words: String) {
        holders.replacements.retirements.rollbackUnknown(route, words)
        retryRollback(route)
    }
}
