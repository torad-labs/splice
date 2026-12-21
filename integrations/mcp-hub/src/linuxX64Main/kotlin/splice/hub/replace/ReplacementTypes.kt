package splice.hub.replace

import splice.hub.handshake.HolderDrain

/** Strongly typed target key replacing ad-hoc `"$server\n$launch"` string concatenation in front maps. */
data class RouteKey(val server: String, val launch: String) {
    fun wire(): String = "$server$ROUTE_KEY_DELIMITER$launch"
}

/** Codec for the wire representation of [RouteKey] persisted in `front.json`. */
internal class RouteKeyCodec {
    fun parse(wire: String): RouteKey? {
        val split = wire.indexOf(ROUTE_KEY_DELIMITER)
        return if (split <= 0) null else RouteKey(wire.substring(0, split), wire.substring(split + 1))
    }
}

/** Exhaustive replacement-drain lifecycle phases. Every transition uses exhaustive `when` with no `else` branch. */
internal enum class ReplacementPhase(val wire: String) {
    PAUSED("admission_paused"),
    CANDIDATE_STARTING("candidate_starting"),
    CANDIDATE_READY("candidate_ready"),
    CANDIDATE_BLOCKED("candidate_blocked"),
    COMMITTING("candidate_committing"),
    ROUTED("candidate_routed"),
    RETIRING("retiring_old_holder"),
    RETIRE_BLOCKED("retire_blocked"),
    ROLLBACK_PENDING("rollback_pending"),
    ROLLING_BACK("rolling_back"),
    RETIRE_UNKNOWN("retirement_unknown"),
    ROLLBACK_UNKNOWN("rollback_unknown"),
    OLD_HOLDER_LOST("old_holder_lost"),
    UNPINNING("unpinning"),
    ;

    val pausesAdmission: Boolean
        get() = when (this) {
            PAUSED,
            CANDIDATE_STARTING,
            CANDIDATE_READY,
            CANDIDATE_BLOCKED,
            COMMITTING,
            ROUTED,
            RETIRING,
            RETIRE_BLOCKED,
            ROLLBACK_PENDING,
            ROLLING_BACK,
            RETIRE_UNKNOWN,
            ROLLBACK_UNKNOWN,
            OLD_HOLDER_LOST,
            UNPINNING,
            -> true
        }

    val acceptsCandidateStart: Boolean
        get() = when (this) {
            PAUSED,
            CANDIDATE_STARTING,
            CANDIDATE_READY,
            CANDIDATE_BLOCKED,
            -> true
            COMMITTING,
            ROUTED,
            RETIRING,
            RETIRE_BLOCKED,
            ROLLBACK_PENDING,
            ROLLING_BACK,
            RETIRE_UNKNOWN,
            ROLLBACK_UNKNOWN,
            OLD_HOLDER_LOST,
            UNPINNING,
            -> false
        }

    val resumable: Boolean
        get() = when (this) {
            PAUSED,
            CANDIDATE_STARTING,
            CANDIDATE_READY,
            CANDIDATE_BLOCKED,
            UNPINNING,
            -> true
            COMMITTING,
            ROUTED,
            RETIRING,
            RETIRE_BLOCKED,
            ROLLBACK_PENDING,
            ROLLING_BACK,
            RETIRE_UNKNOWN,
            ROLLBACK_UNKNOWN,
            OLD_HOLDER_LOST,
            -> false
        }

    val retriesRetirement: Boolean
        get() = when (this) {
            RETIRE_BLOCKED,
            RETIRE_UNKNOWN,
            -> true
            PAUSED,
            CANDIDATE_STARTING,
            CANDIDATE_READY,
            CANDIDATE_BLOCKED,
            COMMITTING,
            ROUTED,
            RETIRING,
            ROLLBACK_PENDING,
            ROLLING_BACK,
            ROLLBACK_UNKNOWN,
            OLD_HOLDER_LOST,
            UNPINNING,
            -> false
        }

    val verifiesToReady: Boolean
        get() = when (this) {
            PAUSED,
            CANDIDATE_STARTING,
            CANDIDATE_BLOCKED,
            -> true
            CANDIDATE_READY,
            COMMITTING,
            ROUTED,
            RETIRING,
            RETIRE_BLOCKED,
            ROLLBACK_PENDING,
            ROLLING_BACK,
            RETIRE_UNKNOWN,
            ROLLBACK_UNKNOWN,
            OLD_HOLDER_LOST,
            UNPINNING,
            -> false
        }

    val reconnectsOnRecovery: Boolean
        get() = when (this) {
            CANDIDATE_STARTING,
            CANDIDATE_READY,
            COMMITTING,
            ROUTED,
            RETIRING,
            RETIRE_BLOCKED,
            -> true
            PAUSED,
            CANDIDATE_BLOCKED,
            ROLLBACK_PENDING,
            ROLLING_BACK,
            RETIRE_UNKNOWN,
            ROLLBACK_UNKNOWN,
            OLD_HOLDER_LOST,
            UNPINNING,
            -> false
        }

    val replaysAfterReconnect: Boolean
        get() = when (this) {
            COMMITTING,
            RETIRING,
            RETIRE_BLOCKED,
            -> true
            PAUSED,
            CANDIDATE_STARTING,
            CANDIDATE_READY,
            CANDIDATE_BLOCKED,
            ROUTED,
            ROLLBACK_PENDING,
            ROLLING_BACK,
            RETIRE_UNKNOWN,
            ROLLBACK_UNKNOWN,
            OLD_HOLDER_LOST,
            UNPINNING,
            -> false
        }

    fun onCandidateFailed(): ReplacementPhase = when (this) {
        ROUTED -> ROLLBACK_PENDING
        RETIRING, RETIRE_BLOCKED -> RETIRE_UNKNOWN
        ROLLING_BACK, ROLLBACK_UNKNOWN -> ROLLBACK_UNKNOWN
        ROLLBACK_PENDING, RETIRE_UNKNOWN -> this
        PAUSED,
        CANDIDATE_STARTING,
        CANDIDATE_READY,
        CANDIDATE_BLOCKED,
        COMMITTING,
        OLD_HOLDER_LOST,
        UNPINNING,
        -> CANDIDATE_BLOCKED
    }

    fun onOldHolderLost(): ReplacementPhase = when (this) {
        RETIRING, RETIRE_BLOCKED, RETIRE_UNKNOWN -> this
        PAUSED,
        CANDIDATE_STARTING,
        CANDIDATE_READY,
        CANDIDATE_BLOCKED,
        COMMITTING,
        ROUTED,
        ROLLBACK_PENDING,
        ROLLING_BACK,
        ROLLBACK_UNKNOWN,
        OLD_HOLDER_LOST,
        UNPINNING,
        -> OLD_HOLDER_LOST
    }
}

/** Decodes persisted wire phase values without an open-ended fallback. */
internal class ReplacementPhaseCodec {
    fun parse(wire: String?): ReplacementPhase {
        if (wire == null) return ReplacementPhase.PAUSED
        return requireNotNull(ReplacementPhase.entries.firstOrNull { it.wire == wire }) {
            "unknown replacement phase: $wire"
        }
    }
}

/** Explicit persistence outcome for an atomic hub checkpoint proposal. */
internal enum class CheckpointOutcome {
    COMMITTED,
    NOT_COMMITTED,
    UNKNOWN,
}

/** Proposed holder-field update serialized into a hub checkpoint before swapping in-memory state. */
internal data class HolderReplacementPatch(
    val socket: String,
    val generation: String?,
    val retirementFence: String?,
    val exitConfirmedGeneration: String?,
)

/** Proposed route update serialized into a hub checkpoint before swapping in-memory state. */
internal data class RoutePatch(
    val socket: String?,
    val generation: String?,
    val listing: String?,
)

/** Complete proposed state delta persisted atomically before any live replacement state is swapped. */
internal data class ReplacementCheckpointProposal(
    val drains: Map<RouteKey, HolderDrain>,
    val holders: Map<String, HolderReplacementPatch> = emptyMap(),
    val routes: Map<RouteKey, RoutePatch> = emptyMap(),
)

internal const val ROUTE_KEY_DELIMITER = '\n'
