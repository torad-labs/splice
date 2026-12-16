package splice.core.turn

/** Shared by control receipts and evidence records, on both sides of the loopback connection. */
public const val GYM_SCHEMA: String = "splice.gym-requests.v1"
public const val GYM_TOOL_POLICY_DIGEST: String = "tool_policy_digest"
public const val GYM_TOOL_POLICY: String = "tool_policy"
public const val GYM_EPISODE_FIELD: String = "episode_id"

/** Local correlation only. The entire namespace is private, including unknown future names. */
public object GymHeaders {
    private const val GYM_PREFIX = "x-splice-gym-"
    public const val PROOF: String = GYM_PREFIX + "proof"
    public const val RUN: String = GYM_PREFIX + "run-id"
    public const val GYM_EPISODE_ID: String = GYM_PREFIX + "episode-id"
    public const val DECISION: String = GYM_PREFIX + "decision"
    public const val CLIENT_ATTEMPT: String = GYM_PREFIX + "attempt"
    public const val GYM_REQUEST_ID: String = GYM_PREFIX + "request-id"

    public fun reserved(name: String): Boolean = name.startsWith(GYM_PREFIX, ignoreCase = true)
}

/** A capability for one admitted physical request, never the credentials that established it.
 * Implementations only offer typed facts; no consumer I/O or backpressure on the turn path. */
public interface GymRequestObservation : ToolSurfaceEventSink {
    public fun upstream(transport: GymTransport, status: Int?, elapsedMs: Long)
    public fun completed(outcome: GymOutcome, usage: ObservedUsage?)
}

public enum class GymTransport { HTTP, WS }
public enum class GymOutcome { OK, STOPPED, ERROR, EMPTY }
