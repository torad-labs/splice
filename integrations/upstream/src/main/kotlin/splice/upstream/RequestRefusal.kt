// NEW: failure-handling slice 1 (2026-10-26). A request a provider refuses before any turn is built, as its sealed
// cause. The cause decides the answer (ClientWire, at admission), and since slice 2 the line a person reads is
// SpliceLines' own, written from the cause, so the refusing site words nothing.
package splice.upstream

import splice.core.failure.FailureCause
import splice.core.parse.AnthropicTurnBody

/** A provider that carries work from admission into construction. Only the admitted request owns the result. */
public interface RequestPlanner : Provider {
    public fun admitRequest(body: AnthropicTurnBody): RequestAdmission

    override fun requestRefusal(body: AnthropicTurnBody): RequestRefusal? = admitRequest(body).refusal
}

public data class RequestAdmission(public val refusal: RequestRefusal?, public val build: AdmittedTurnBuilder)

/** Build the view the head sends, which can include an agent id absent at admission. */
public fun interface AdmittedTurnBuilder {
    public operator fun invoke(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn
}

/** A caller constraint this provider cannot honour, as why it was refused ([cause]). [detail] is what the refusing
 *  site saw beyond the cause, for daemon.log alone (an unrecognized field's name, which the client's line lacks). */
public data class RequestRefusal(val cause: FailureCause.Splice.Declined, val detail: String? = null)
