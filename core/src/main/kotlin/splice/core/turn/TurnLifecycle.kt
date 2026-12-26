// NEW: generic per-request lifecycle observation for modes. A source offers an observer for one admitted
// physical request; the observer hears each upstream attempt and the turn's settled outcome and measured usage.
// Implementations must return promptly and must not do I/O on the turn path.
package splice.core.turn

import splice.core.wire.HttpStatus

/** The authenticated principal of a local native chat request, without its credential. */
public data class NativePrincipal(val keyId: String, val person: String, val command: String)

/** Which client door admitted the request. */
public enum class TurnLifecycleKind { MESSAGES, NATIVE_CHAT }

/** The local identity facts of one admitted request, never credentials. */
public data class TurnLifecycleIdentity(
    val sessionId: String?,
    val launchOwner: String?,
    val head: String?,
    val caller: String?,
    val model: String?,
)

/** One admitted client request, carrying only local request headers and identity facts, never credentials. */
public data class TurnLifecycleStart(
    val identity: TurnLifecycleIdentity,
    val kind: TurnLifecycleKind,
    val headers: Map<String, List<String>>,
    val native: NativePrincipal? = null,
)

/** A capability for one admitted physical request. */
public interface TurnLifecycleObserver : ToolSurfaceEventSink {
    /** One upstream transport attempt ended, including failed attempts and failover. */
    public fun upstream(transport: TurnTransport, status: Int?, elapsedMs: Long)

    /** The turn settled. [usage] is null when usage was not fully measured. */
    public fun completed(outcome: TurnLifecycleOutcome, usage: ObservedUsage?)
}

public enum class TurnTransport { HTTP, WS }
public enum class TurnLifecycleOutcome { OK, STOPPED, ERROR, EMPTY }

/** Outcome of pre-dispatch turn admission. */
public sealed class TurnLifecycleDecision {
    /** No observer owns this request. */
    public data object NotApplicable : TurnLifecycleDecision()

    /** Request is admitted; [observer] hears upstream attempts, tool-surface events, and settle. */
    public data class Admitted(val observer: TurnLifecycleObserver) : TurnLifecycleDecision()

    /** Request is denied before any upstream dispatch with HTTP 403 or 409. */
    public data class Denied(
        val status: Int,
        val reason: String,
        val code: String = "mode_denied",
    ) : TurnLifecycleDecision() {
        init {
            require(status == HttpStatus.FORBIDDEN || status == HttpStatus.CONFLICT) {
                "Denied status must be 403 or 409, got $status"
            }
            require(reason.isNotBlank()) { "Denied reason must not be blank" }
            require(code.isNotBlank()) { "Denied code must not be blank" }
        }
    }
}

/** Admission-time offer port. Return null when no observer wants this request; never wait or do I/O here. */
public fun interface TurnLifecycleSource {
    public fun begin(start: TurnLifecycleStart): TurnLifecycleObserver?

    /** Pre-dispatch admission check. Defaults to wrapping [begin]. */
    public fun admit(start: TurnLifecycleStart): TurnLifecycleDecision =
        begin(start)?.let(TurnLifecycleDecision::Admitted) ?: TurnLifecycleDecision.NotApplicable

    /** Additional lowercase header prefixes to include in [TurnLifecycleStart.headers] (never credentials). */
    public fun observedHeaderPrefixes(): Set<String> = emptySet()
}
