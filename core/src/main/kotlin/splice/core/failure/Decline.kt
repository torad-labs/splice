// NEW: failure-handling slice 1 (2026-10-26). Why splice refused a request before any provider saw it: the facts of
// FailureCause.Splice.Declined, apart from the leaves so each file holds one idea.
package splice.core.failure

import java.time.Instant

/** Why splice refused a request before any provider saw it. Each case carries only the facts its site has. */
public sealed class Decline {
    /** The body is over the head's size limit of [limit] bytes; [bytes] is its size where the request declared it. */
    public data class TooLarge(val bytes: Long?, val limit: Long) : Decline()

    /** The body is within the size limit, but holding it takes more of the heap than one request may have: [weight]
     *  bytes against [limit]. A weight is not the request's size, so its line names neither. */
    public data class Unfit(val weight: Long, val limit: Long) : Decline()

    /** The heap is busy with other bodies; this one fits once they are done. */
    public data object HeapBusy : Decline()

    /** Every server of the provider [provider] that can take a turn already holds [each], the most server mode's
     *  `inflight_per_upstream` lets each hold at once (#791): the turn is sent nowhere rather than past the cap, and
     *  fits once one of theirs ends. */
    public data class UpstreamsFull(val provider: String, val each: Int) : Decline()

    /** The head's daily spend budget is reached and its action is block, until the budget's day ends at [resetsAt],
     *  the machine's own midnight. [limit] is the operator's own figure as splice spells an amount: V4-240 keeps every
     *  dollar figure in one place (splice.usage.ApiCostText.limit), which core cannot reach, so the amount arrives
     *  spelled and the line around it is still SpliceLines'. */
    public data class Budget(val limit: String, val resetsAt: Instant) : Decline()

    /** The compaction preflight's size bound refused the request before sending it, against the model's window of
     *  [windowTokens]. */
    public data class Preflight(
        val kind: PreflightKind,
        val windowTokens: Long,
        val compactionFit: CompactionFit? = null,
    ) : Decline()

    /** The body could not be read whole or parsed. */
    public data class BadBody(val readBytes: Long, val declaredBytes: Long?) : Decline()

    public data object ReadTimeout : Decline()

    /** A model this head does not serve. */
    public data class UnknownModel(val model: String) : Decline()

    /** No verified place for this model right now; this attempt is not sent upstream. */
    public data class ModelUnavailable(val model: String) : Decline()

    /** A request whose Host header is not this machine (the DNS-rebinding refusal). */
    public data object ForeignHost : Decline()

    /** The local gateway credentials were missing or wrong. */
    public data object BadLocalKey : Decline()

    /** A head that holds logins of its own serves them only to sessions splice started, and this caller named no launch
     *  proof and forwarded none of those logins (PR #247 review, Oct 29). Its key was never the question. */
    public data object NotLaunched : Decline()

    /** One of splice's own keys reached a head that forwards the caller's own login, in that login's place:
     *  [variables] are the launching environment's variables that put it there, which the person unsets
     *  (ClientAuth.allowUnlessOwnKey). */
    public data class SpliceKeyAsLogin(val variables: List<String>) : Decline()

    /** A liveness probe, which never dispatches a turn. */
    public data object LivenessProbe : Decline()

    /** A turn shared from another machine runs on a login this machine holds, and this head has none free for it. */
    public data object NoSharedLogin : Decline()

    /** The session does not permit a requested or returned tool. */
    public data class ToolPolicyDisallowed(val detail: String) : Decline()

    /** A request feature the head cannot carry or guarantee. */
    public data class Untranslatable(val what: RequestFeature) : Decline()

    /** The request carries [fields], which splice does not know or whose value it does not know, and the person turned
     *  off running such turns without them (knob `leaveOutUnknownFields`): in splice.toml's [table], or with none, for
     *  every route that sets no value of its own. */
    public data class UnknownFields(val fields: List<String>, val table: String?) : Decline()

    /** Capability [name] (docs/specs/harness.md, decision 6) refused the turn with its worker's own [reason]. */
    public data class CapabilityRefused(val name: String, val reason: String) : Decline()

    /** Capability [name], which fails closed, could not finish its work: [why] says what went wrong, never a key. */
    public data class CapabilityFailed(val name: String, val why: String) : Decline()

    /** Mode [name]'s hook refused the turn with its own [reason] (modes/README.md, "Hooks"). */
    public data class ModeRefused(val name: String, val reason: String) : Decline()
}

public enum class PreflightKind { COMPACT_OVERFLOW, COMPACTABLE, FIRST_EXCHANGE }

public enum class RequestFeature {
    OUTPUT_FORMAT,
    STRUCTURED_OUTPUT,
    DOCUMENT_CITATIONS,
    TOOL_CHOICE,
    TOP_K,
    STOP_SEQUENCES,
    SERVICE_TIER,
    SPEED,
    CONTAINER,
    INFERENCE_GEO,
    USER_PROFILE_ID,
    WORKSPACE_ID,
    CACHE_ONLY_WARMUP,
    TOOL_STRICTNESS,
    TOOL_ALLOWED_CALLERS,
    TOOL_TYPE,
    TOOL_INPUT_EXAMPLES,
    TOOL_EAGER_INPUT_STREAMING,
    DYNAMIC_TOOL_REMOVAL,
}
