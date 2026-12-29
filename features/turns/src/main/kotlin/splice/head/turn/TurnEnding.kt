// PORT-OF: splice/gateway/head/TurnDriver.kt (emitFailure, emitConnReset) @ 86f1411 — invariants
// unchanged: the honest-error-frame surface — one error frame per failure class, and the shared
// conn-reset path for raw tears and reissue-exhausted StreamTornBeforeClient. Its own file (HD-24)
// because this IS the L3 honesty contract: anything that is not a known turn failure and not an
// Exception (i.e. an Error) rethrows — never swallowed. Connection-class endings live in
// TurnConnEnd; auth/upstream-HTTP endings live in TurnKnownEnd (concentration, 2026-08-19).
package splice.head.turn

import io.ktor.http.URLParserException
import splice.core.failure.FailureCause
import splice.core.perf.OutcomeTag
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.head.HeadHealthCounters
import splice.upstream.transport.NoPlaceLeft
import splice.upstream.transport.SseFrameTooLarge
import splice.upstream.transport.StreamTornBeforeClient
import splice.upstream.transport.TurnDeclined
import splice.upstream.transport.UpstreamAuthMissing
import splice.upstream.transport.UpstreamEnding
import splice.upstream.transport.UpstreamFailed

internal class TurnEnding(
    private val log: LogSink,
    private val telemetry: TurnTelemetry,
    private val health: HeadHealthCounters,
    private val connEnd: TurnConnEnd,
    private val knownEnd: TurnKnownEnd,
) {
    /** The one terminal for a round that never had an outcome: one surface per ending, and the compiler checks the
     *  list. */
    suspend fun emitEnding(drive: TurnDrive, ending: UpstreamEnding) {
        when (ending) {
            is UpstreamAuthMissing -> knownEnd.emitAuthMissing(drive, ending.why)
            is UpstreamFailed -> knownEnd.emitFailed(drive, ending)
            is StreamTornBeforeClient -> connEnd.emitTorn(drive, ending)
            is NoPlaceLeft -> connEnd.emitNoPlace(drive, ending)
            is SseFrameTooLarge -> connEnd.emitOversized(drive, ending)
            is TurnDeclined -> knownEnd.emitDeclined(drive, ending)
        }
    }

    /** One honest error frame per failure class; anything that is not a known turn failure and
     *  not an Exception (i.e. an Error) rethrows — never swallowed. Every Exception, checked ones included, ends here
     *  since the turn boundary became total (TurnFailures, 2026-11-09): a URISyntaxException or an ExecutionException
     *  out of a drive is the same defect class as an IllegalStateException. */
    suspend fun emitFailure(drive: TurnDrive, e: Throwable) {
        if (connEnd.tryEmit(drive, e)) return
        when (e) {
            is Exception -> {
                // e.g. a URL-parse error from a bad base_url, an IllegalState out of Ktor
                // internals. Previously ESCAPED: truncated 200, no error frame, no perf row.
                //
                // The line names the runtime class and the splice line it came from, never the message, which
                // can quote a header or a body (SafeFailureText).
                // A `when` over IllegalArgumentException/IllegalStateException was tried and is
                // wrong (HD-18 review): the BASE classes the boundary converts are a closed set,
                // but the SUBCLASSES that actually arrive are not, and it is the subclass that
                // names the bug source. io.ktor.http.URLParserException IS an IllegalStateException
                // and kotlinx.serialization.SerializationException IS an IllegalArgumentException —
                // the two shapes the comment above names — so the `when` erased precisely the
                // identity this L3-honesty line exists to report.
                val kind = e::class.simpleName ?: "unnamed failure"
                val said = SafeFailureText.render(e) + SafeFailureText.site(e)
                log(telemetry.errTurn("unexpected", drive, ": $kind: $said"))
                // DR-128: account BEFORE the emit — a dead-client write makes emitError rethrow
                // after sealing, and the turn must not vanish from the perf JSONL and G20
                // counters. Same law on every failure surface (TurnConnEnd, TurnKnownEnd).
                val permanent = e is URLParserException
                val cause = FailureCause.Splice.Internal(escaped = true, permanent = permanent)
                drive.markPermanent(permanent)
                telemetry.recordPerf(drive, OutcomeTag.UNEXPECTED.wire, ending = cause)
                health.local() // internal gateway bug (e.g. bad base_url parse)
                // V4-81, NARROWED BY THE ORCHESTRATOR'S RULING. This arm catches EVERY non-Error
                // RuntimeException at the turn boundary, and the operator law (V4-62) is retry on
                // any error — a generic internal bug is exactly the class where a transient fault
                // must come back on its own, so the arm stays RETRYABLE (pre-content that means the
                // emitter wires it as overloaded_error, the pre-V4-81 behaviour).
                //
                // The ONE exception is the config-parse case, and it is named as a single concrete
                // type rather than guessed at by base class: io.ktor.http.URLParserException is what
                // an unparseable or invalid base_url produces, it is a property of STATIC
                // CONFIGURATION rather than of any response, and the same broken config throws it
                // identically on every re-send. That one keeps api_error and ends the session on the
                // honest verdict instead of spending 300 re-sends at six upstream attempts each.
                //
                // WHY THE SET IS THIS NARROW, deliberately: the alternative — treating every
                // IllegalStateException or every parse-shaped failure as permanent — is the base-class
                // test this arm's own comment above rejects, and it would make a genuinely transient
                // fault non-retryable. If some other config failure reaches this arm as a different
                // type it stays RETRYABLE, which is the pre-V4-81 behaviour and never worse than it;
                // widening the set is a deliberate act that needs its own named entry here.
                drive.emitter.emitError(cause)
            }
            else -> throw e // Errors (OOM etc.) are not turn failures — never masked
        }
    }
}
