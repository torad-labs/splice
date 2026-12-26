// NEW: generic per-request turn observation for modes (modes/README.md, "Turn observation"). A mode sees local
// request headers, the authenticated native principal and launch facts at request start, every upstream transport
// attempt as it ends, and the settled outcome and measured usage.
package splice.modes.api

import splice.core.wire.HttpStatus

/** Outcome of pre-dispatch admission for one local request. */
public sealed class ModeTurnDecision {
    /** This request is not owned by the mode. */
    public data object NotApplicable : ModeTurnDecision()

    /** Request is admitted; [listener] observes upstream attempts, tool-surface events, and settle. */
    public data class Admitted(val listener: ModeTurnListener) : ModeTurnDecision()

    /** Request is denied before upstream dispatch with HTTP 403 or 409 and safe client [reason]. */
    public data class Denied(
        val status: Int,
        val reason: String,
        val code: String = "mode_denied",
    ) : ModeTurnDecision() {
        init {
            require(status == HttpStatus.FORBIDDEN || status == HttpStatus.CONFLICT) {
                "Denied status must be 403 or 409, got $status"
            }
            require(reason.isNotBlank()) { "Denied reason must not be blank" }
            require(code.isNotBlank()) { "Denied code must not be blank" }
        }
    }
}

/** A mode that observes admitted requests and may deny local requests before upstream dispatch. */
public interface ModeTurnObserver {
    /** Begin observing one request; null when this request is not the mode's. Must return promptly and do no I/O. */
    public fun begin(request: ModeTurnRequest): ModeTurnListener? = null

    /** Pre-dispatch admission check. Defaults to adapting [begin]. Must return promptly and do no I/O. */
    public fun admit(request: ModeTurnRequest): ModeTurnDecision =
        begin(request)?.let(ModeTurnDecision::Admitted) ?: ModeTurnDecision.NotApplicable

    /** Additional lowercase header name prefixes this mode inspects on [ModeTurnRequest.headers]
     *  (e.g. `setOf("x-qgre-")`). Credential headers are always excluded by the host. */
    public val observedHeaderPrefixes: Set<String> get() = emptySet()
}

/** The local identity facts of one admitted request. */
public data class ModeTurnIdentity(
    val sessionId: String?,
    val launchOwner: String?,
    val head: String?,
    val caller: ModeCaller?,
    val model: String?,
    val kind: ModeTurnKind,
)

/** One admitted request's local identity. [headers] carries all values of `x-splice-*` request-local headers
 *  and Claude Code's `x-claude-code-session-id`, `x-claude-code-agent-id` and `x-claude-code-parent-agent-id`. */
public data class ModeTurnRequest(
    val identity: ModeTurnIdentity,
    val headers: Map<String, List<String>>,
    val native: ModeNativePrincipal? = null,
    val launch: ModeLaunchInfo? = null,
    val store: ModeStore,
) {
    public val sessionId: String? get() = identity.sessionId
    public val launchOwner: String? get() = identity.launchOwner
    public val head: String? get() = identity.head
    public val caller: ModeCaller? get() = identity.caller
    public val model: String? get() = identity.model
    public val kind: ModeTurnKind get() = identity.kind
}

public enum class ModeTurnKind { MESSAGES, NATIVE_CHAT }

/** Callbacks for one request. Implementations must return promptly and must not do I/O on the turn path. */
public interface ModeTurnListener {
    public fun attempt(attempt: ModeUpstreamAttempt) {}

    public fun settle(settle: ModeTurnSettle) {}

    /** The request's tool declarations were shaped; [metrics] reports the policy digest and kept counts. */
    public fun onToolSurfaceApplied(metrics: splice.core.turn.ToolSurfaceTurnMetrics) {}

    /** A disallowed tool call was observed under the request's policy. */
    public fun onDisallowedToolCall(mode: splice.core.turn.DisallowedToolCallMode) {}
}

/** One upstream physical attempt that ended, including a failed connect and each failover attempt. */
public data class ModeUpstreamAttempt(
    val transport: ModeTransport,
    val status: Int?,
    val elapsedMs: Long,
)

public enum class ModeTransport(public val wire: String) {
    HTTP("http"),
    WS("ws"),
}

/** The settled turn: its outcome and usage, null when usage was not fully measured. */
public data class ModeTurnSettle(val outcome: ModeTurnOutcome, val usage: ModeUsage?)

public enum class ModeTurnOutcome(public val wire: String) {
    OK("ok"),
    STOPPED("stopped"),
    ERROR("error"),
    EMPTY("empty"),
}

/** Perf-row usage: input is inclusive of cache reads and writes. */
public data class ModeUsage(
    val input: Long,
    val output: Long,
    val cacheRead: Long,
    val cacheCreation: Long,
)

/** The authenticated principal of a local native chat request, without its credential. */
public data class ModeNativePrincipal(val keyId: String, val person: String, val command: String)

/** A launched session's liveness and mod opt-out as splice knows it now. */
public data class ModeLaunchInfo(
    val owner: String,
    val pid: Long?,
    val alive: Boolean,
    val modsOff: Boolean,
    val modsOffNames: Set<String>,
) {
    public fun suppresses(mode: String): Boolean = modsOff || mode in modsOffNames
}
