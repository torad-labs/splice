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
     *  [windowTokens]. [inputTokens] is the input it measured, and [otherModels] the models the caller could ask
     *  instead; both empty where the site has neither. */
    public data class Preflight(
        val kind: PreflightKind,
        val windowTokens: Long,
        val compactionFit: CompactionFit? = null,
        val inputTokens: Long? = null,
        val otherModels: List<ModelRoom> = emptyList(),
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

/** A request feature some head cannot carry. [reason]: why, as its refusal says it after the head's name. */
public enum class RequestFeature(internal val reason: String) {
    OUTPUT_FORMAT("cannot carry the output format this request asks for"),
    STRUCTURED_OUTPUT("cannot carry the structured output this request asks for"),
    DOCUMENT_CITATIONS("cannot translate the requested document citations"),
    TOOL_CHOICE("cannot guarantee the tool choice this request asks for"),
    TOP_K("cannot carry top_k sampling for this request"),
    STOP_SEQUENCES("cannot carry the stop sequences this request asks for"),
    SERVICE_TIER("cannot carry the service tier this request asks for"),
    SPEED("cannot carry the speed setting this request asks for"),
    CONTAINER("cannot carry the container this request asks for"),
    INFERENCE_GEO("cannot carry the inference region this request asks for"),
    USER_PROFILE_ID("cannot carry the user profile this request asks for"),
    WORKSPACE_ID("cannot carry the workspace this request asks for"),
    CACHE_ONLY_WARMUP("cannot carry a cache-only warmup request"),
    TOOL_STRICTNESS("cannot guarantee strict tool calling for this request"),
    TOOL_ALLOWED_CALLERS("cannot carry this tool's caller restriction"),
    TOOL_TYPE("cannot carry this native tool type"),
    TOOL_INPUT_EXAMPLES("cannot carry this tool's input examples"),
    TOOL_EAGER_INPUT_STREAMING("cannot carry eager tool-input streaming for this request"),
    NAMED_WEIGHTS("cannot show which weights would answer this request"),
    WEIGHTS_DIGEST("cannot read the weights digest this request names"),
    DYNAMIC_TOOL_REMOVAL("cannot enforce a mid-conversation tool removal for this request"),
}
