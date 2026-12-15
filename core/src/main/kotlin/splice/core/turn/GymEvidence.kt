package splice.core.turn

/** Local correlation only. The entire namespace is private, including unknown future names. */
public object GymHeaders {
    private const val PREFIX = "x-splice-gym-"
    public const val PROOF: String = PREFIX + "proof"
    public const val RUN: String = PREFIX + "run-id"
    public const val EPISODE: String = PREFIX + "episode-id"
    public const val DECISION: String = PREFIX + "decision"
    public const val ATTEMPT: String = PREFIX + "attempt"
    public const val REQUEST: String = PREFIX + "request-id"

    public fun reserved(name: String): Boolean = name.startsWith(PREFIX, ignoreCase = true)
}

/** A capability for one admitted physical request, never the credentials that established it.
 * Implementations only offer typed facts; no consumer I/O or backpressure on the turn path. */
public interface GymRequestObservation {
    public fun upstream(transport: GymTransport, status: Int?, elapsedMs: Long)
    public fun completed(outcome: GymOutcome, usage: ObservedUsage?)
}

public enum class GymTransport { HTTP, WS }
public enum class GymOutcome { OK, STOPPED, ERROR, EMPTY }
