// NEW: auth-missing / upstream-failed endings, split from TurnEnding
// (concentration, 2026-08-19) so emitFailure is not billed for this surface. Same-package.
package splice.head.turn

import splice.core.failure.ClientWire
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.turn.ErrorType
import splice.core.util.ERR_SNIPPET
import splice.core.util.LogSink
import splice.head.HeadHealthCounters
import splice.head.perf.PerfFailure
import splice.upstream.Provider
import splice.upstream.transport.HeaderRedaction
import splice.upstream.transport.TurnDeclined
import splice.upstream.transport.UpstreamFailed

internal class TurnKnownEnd(
    private val provider: Provider,
    private val log: LogSink,
    private val telemetry: TurnTelemetry,
    private val health: HeadHealthCounters,
) {

    /** The local credentials were missing: no upstream call ever happened. The line names the login command. */
    suspend fun emitAuthMissing(drive: TurnDrive, why: String? = null) {
        log(telemetry.errTurn("auth-missing", drive, ": no upstream credentials"))
        val cause = FailureCause.Splice.NoLogin(provider.loginCommand.ifEmpty { null }, why)
        // DR-128: account BEFORE the emit — a dead-client write makes emitError rethrow after
        // sealing, and the turn must not vanish from the perf JSONL and G20 counters (the
        // 2026-07-19 storm shape: dead clients + failing upstream). Same law on every surface.
        telemetry.recordPerf(drive, OutcomeTag.AUTH_MISSING.wire, ending = cause)
        health.local() // no upstream call ever happened: missing local credentials
        drive.emitter.emitError(cause)
    }

    /** splice refused the turn on its own word once the response was open (a capability's refusal, or one that failed
     *  closed): nothing went upstream, and the refusal is the stream's error. */
    suspend fun emitDeclined(drive: TurnDrive, e: TurnDeclined) {
        val unavailable = e.cause.why is Decline.ModelUnavailable
        val detail = if (unavailable) ": no eligible upstream for this attempt" else ": refused before it went upstream"
        log(telemetry.errTurn("refused", drive, detail))
        telemetry.recordPerf(drive, OutcomeTag.REFUSED.wire, ending = e.cause)
        // Missing placement is neither a health fault nor a reason to open an otherwise uncommitted stream.
        if (!unavailable) {
            health.local()
            drive.emitter.noticeRefusal(e.cause)
        }
        drive.emitter.emitError(e.cause)
    }

    /** The upstream host's own refusal after retries. Its cause was read once, where the retry loop gave up; V4-242's
     *  rule is in that reading: a 401 naming a credential the failing attempt did not send is the upstream's own
     *  failure, never the user's sign-in (ForeignCredential). */
    suspend fun emitFailed(drive: TurnDrive, e: UpstreamFailed) {
        // A hold that ended without the turn going on ends the turn as itself (failure-handling slice 5).
        val cause = e.ending
        val type = ClientWire.ownType(cause)
        val status = e.evidence.status
        // The words the upstream failed in, with a header it quoted of its own losing that value (fix 4, Oct 27: a
        // refusal that quotes the request's headers would otherwise write the turn state into the daemon log).
        val said = HeaderRedaction.redactText(e.evidence.message).take(ERR_SNIPPET)
        val detail = "type=${type.wireName} status=$status msg=$said"
        val outcome = endingTag(drive, e)
        log(telemetry.errTurn(outcome.wire, drive, detail))
        // The provider's words stay in the log above and on the row below; the client reads the line the emitter's
        // voice composes for the cause (failure-handling slice 2).
        // The emitter first decides the pending HTTP status. Record the resulting trace and
        // perf row in finally, so a dead-client write still counts the exact failure, its cause,
        // and the retry loop's attempt count. The pre-commit 400 must not leave a 200 trace.
        accountFailure(e, type)
        // V4-81: the emitter asks ClientWire for the wire type, which keeps a permanent cause's own.
        // Classified context overflow before client content can still choose HTTP 400.
        try {
            drive.emitter.emitError(cause)
        } finally {
            drive.markPermanent(cause.permanent)
            status?.let { drive.perf.setCount(PerfKeys.PROVIDER_STATUS, it.toLong()) }
            telemetry.recordPerf(
                drive,
                outcome.wire,
                type == ErrorType.RATE_LIMIT,
                // V4-444: the provider's own words, or nothing: no status means no answer came back, and
                // ForeignCredential judged them from the reading BEFORE its own rewrite, whose clause splice
                // wrote for the CLIENT and would sit wrongly under this label.
                PerfFailure(cause = cause.persisted.name, layers = e.layers, providerMessage = e.evidence.said),
                // A dead client's write leaves no line written, and the trace still says the one it was told.
                ending = cause,
            )
        }
    }

    private fun accountFailure(error: UpstreamFailed, type: ErrorType) {
        health.provider()
        if (error.planLimit == null && type == ErrorType.RATE_LIMIT) health.rateLimited()
    }

    /** V4-419: the tag an upstream failure ends the turn on. One caused by a spent plan window ends
     *  [OutcomeTag.PLAN_LIMIT], whose line names the reset its cause carries; the provider's own 429 relayed to the
     *  client is [OutcomeTag.RATE_LIMIT_RELAYED], a rate limit and not a give-up; any other 429, a burst with no reply
     *  to relay or the hold armed behind one, is [OutcomeTag.RATE_LIMITED], the tag admission writes for the same hold;
     *  every other one is [OutcomeTag.UPSTREAM_FAILED].
     *
     *  V4-444: the reset instant is also COUNTED on the row, so a surface reading the perf file alone (the console's
     *  Requests list) can say when the window comes back instead of only that it was spent. Before this it was
     *  recorded on one ending out of three: the one where admission turned the request away with every account spent
     *  ([splice.head.admission.ExhaustedAccountAdmission]). */
    private fun endingTag(drive: TurnDrive, failed: UpstreamFailed): OutcomeTag {
        val plan = failed.planLimit ?: return when {
            failed.native != null -> OutcomeTag.RATE_LIMIT_RELAYED
            // Failure-handling slice 3: by what the provider's reader read, not the status it came under. A payment
            // the provider wants is held as a limit is (V4-73), and it keeps the status it was sent with.
            failed.cause is FailureCause.Provider.Limited || failed.cause is FailureCause.Provider.NeedsPayment ->
                OutcomeTag.RATE_LIMITED
            else -> OutcomeTag.UPSTREAM_FAILED
        }
        drive.perf.setCount(PerfKeys.EARLIEST_RESET_EPOCH_SECONDS, plan.resetEpochSeconds)
        // V4-444: and how long the window is, where the upstream said so, so a surface can name the window ("5
        // hours", "Week") instead of only the instant it comes back.
        plan.windowSeconds?.let { drive.perf.setCount(PerfKeys.LIMIT_WINDOW_SECONDS, it) }
        return OutcomeTag.PLAN_LIMIT
    }
}
