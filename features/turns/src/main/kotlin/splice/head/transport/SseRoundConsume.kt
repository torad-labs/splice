// NEW: the SSE success-path consume (slot/start/watchdog/translator/zero-event).
// Split from SseRoundDriver (concentration, 2026-08-19) so neither file is
// billed for the other's subsystems. Same-package.
package splice.head.transport

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import splice.core.perf.PerfKeys
import splice.core.turn.TurnOutcome
import splice.head.turn.TurnDrive
import splice.head.turn.TurnTelemetry
import splice.upstream.NEVER_PINGED_MS
import splice.upstream.PathEvidence
import splice.upstream.PathLiveness
import splice.upstream.Provider
import splice.upstream.StreamRead
import splice.upstream.TurnSignals
import splice.upstream.WsPathPulse
import splice.upstream.failure.FailureEventMask
import splice.upstream.transport.UpstreamResponse
import splice.upstream.transport.UpstreamTransport
import java.io.IOException

internal class SseRoundConsume(
    private val provider: Provider,
    private val zeroEvent: ZeroEventFailure,
    private val telemetry: TurnTelemetry,
    private val tearAwareEvents: TearAwareEvents,
) {
    /** Opens the client's response and answers how long that took. The first-event wait excludes client opening, which
     *  is synchronous downstream delivery too. */
    private suspend fun openClient(drive: TurnDrive): Long {
        val openingStartedMs = drive.perf.elapsedMs()
        val blockedMs: Long
        try {
            drive.emitter.ensureStarted()
        } finally {
            blockedMs = drive.perf.elapsedMs() - openingStartedMs
            drive.perf.maxCount(PerfKeys.UP_BLOCKED_MAX_MS, blockedMs)
        }
        return blockedMs
    }

    suspend fun consume(inputs: WsRoundInputs, resp: UpstreamResponse): StreamRead<TurnOutcome> {
        val drive = inputs.drive
        drive.slot.touch()
        // Upstream answered 2xx and the stream is ours — open the turn on the wire immediately
        // instead of waiting for the first content block. This block runs ONLY on success (see
        // UpstreamClient.attemptRequest), so a pre-stream failure still writes its error frame
        // first and nothing here pre-empts it. Recovers p50 2840ms of frozen screen per codex
        // turn; also gives the keepalive pinger an opened stream to ping into.
        val signals = TurnSignals(
            watchdogFired = { drive.watchdog.fired },
            clientGone = { inputs.clientGone() },
        )
        val translator = provider.streamTranslator(drive.meta, signals)
        translator.prepareSink(inputs.sink)
        val openingMs = openClient(drive)
        val postedAtMs = resp.postedAtMs?.plus(openingMs)
        // Fresh upstream round/attempt: clear a stale Idle sentinel (DR-7). The idle TIER needs no
        // reset — the poller below reads this round's own client-frame probe, so a (possibly long,
        // silent) prefill is judged against firstByteTimeout until the client has seen content.
        // totalCap still spans the whole turn.
        drive.watchdog.resetRound()
        // DR-7: the idle watchdog reaps THIS ROUND, not the turn. It used to cancel inputs.turnJob,
        // which killed driveTurn along with the round — so the translator never returned, the
        // salvaged reasoning died with it, and the fold loop had nothing left to continue from. The
        // round job carries no work of its own; it is a cancellation SIGNAL, and the thing it
        // signals is "stop reading this body". The translator folds the resulting IOException into
        // an honest terminal, and the terminal decision then sees the watchdog sentinel and reports
        // a stall WITH its partial.
        //
        // The cause type is DEFENSIVE, not load-bearing, and this comment used to claim otherwise:
        // it said a CancellationException here would propagate into the turn coroutine and
        // reproduce the bug. codex-splice disproved that by swapping the cause and finding the
        // whole acceptance suite still green — every translator already swallows a cancellation
        // when the watchdog has fired (ResponsesStreamTranslator does it explicitly). IOException
        // is kept because it does not DEPEND on that swallow: it reads as an ordinary torn read on
        // any translator, including one written later that forwards cancellation faithfully.
        //
        // Parented to turnJob so the reverse direction still holds: a client hang-up or the
        // whole-turn totalCap cancels the turn, which cancels this, which aborts the read.
        val roundJob = Job(inputs.turnJob)
        val body = resp.bodyChannel()
        roundJob.invokeOnCompletion { cause -> if (cause != null) body.cancel(IOException(REAPED, cause)) }
        val poller = drive.watchdog.launchIn(
            inputs.scope,
            drive.slot,
            roundJob,
            inputs.frameEmittedThisRound,
            // V4-125: THE SSE PATH PASSES A PULSE NOW. It used to pass none, so the watchdog read
            // the NEVER_PINGED_MS default and every SSE round past its tier was reaped by
            // construction — the idle tier was a verdict the transport had no way to answer, which
            // is how a silent-but-alive backend (a model reasoning, a prefill still running) became
            // a client-visible error. An SSE body has no heartbeat to date, so the evidence is the
            // connection itself: still open and un-errored reads as alive, and the round is HELD.
            // Nothing is lost by holding, because a genuinely dead peer is not discovered here —
            // the transport's TCP keepalive errors the socket out within 25 s and the read
            // failure tears the round, which the re-anchor machinery already owns and acts on at
            // once. The whole-turn cap remains the only wall.
            PathLiveness(
                WsPathPulse { if (body.isClosedForRead) NEVER_PINGED_MS else 0L },
                PathEvidence.OPEN_CONNECTION,
                // V4-125 fallback: the socket reading above says "still open", which is a claim about what
                // the kernel has told us rather than about whether anyone is listening — a half-open
                // connection reads exactly like an idle one. TCP keepalive makes the kernel find out and
                // error the socket (V4-141's KeepaliveSocketFactory, 25 s), but it sees only the TCP peer,
                // so a proxy or edge still answering for a dead origin is asked out of band too. It can only
                // ever SHORTEN a wait the socket alone would have held: a refusal ends the round, an
                // inconclusive probe holds it.
                UpstreamTransport().reachabilityProbe(provider.upstreamUrl),
            ),
        )
        // Leak wall (review 2026-07-19): the attempt's poller dies on EVERY exit of this
        // block — a torn-then-reissued stream used to leak it into `self`, pinning the
        // admission slot ~streamIdle past turn completion. (The client pinger is whole-turn
        // now — launched once in driveOneTurn, cancelled there.)
        try {
            // DR-90: baseline THIS ATTEMPT, not the round — UpstreamClient reuses [inputs] across
            // stream reissues (G5), so a round-scoped baseline would count attempt 1's events against a
            // reissued attempt and skip the G2 zero-event reclassify exactly when the reissue came back
            // as a dead-head body (HTML login 200).
            val eventsBase = drive.perf.count(PerfKeys.EVENTS_IN)
            val capture = ZeroEventCapture(resp.sent)
            val end = RoundEnd(postedAtMs, tearAwareEvents.stamps(drive))
            val mask = FailureEventMask(resp.sent)
            val events = tearAwareEvents.run(drive, body, capture, inputs.frameEmittedThisRound, end)
                .map { event -> mask.masked(event) }
            val rawOutcome = translator.driveTurn(events, end.gate(inputs.sink))
            // An attempt that ended early has no outcome of its own to mark, classify or report.
            end.early()?.let { early ->
                // The request is sent again onto this same sink, so what the torn attempt wrote must not stand beside
                // the answer that replaces it (WsRoundDriver drops a re-served round's draft the same way).
                if (early is StreamRead.Torn) inputs.sink.discard()
                return early
            }
            end.stamps?.failure()?.let { return StreamRead.Read(it) }
            streamEnded(drive, resp, rawOutcome)
            val classified = zeroEvent.classify(
                drive,
                rawOutcome,
                capture.masked(),
                drive.perf.count(PerfKeys.EVENTS_IN) - eventsBase,
                telemetry,
            )
            return StreamRead.Read(drive.emptyReasoning.ended(classified))
        } finally {
            poller.cancel()
            // Completes with no cause on every ordinary exit, so the handler above leaves a healthy
            // channel alone; a no-op if the watchdog already cancelled it.
            roundJob.complete()
        }
    }

    /** The stream ended with an outcome of its own. When the upstream said the last word on the request (the response
     *  completed, with the bill it reported, or the upstream reported why it failed), the request no longer runs there.
     *  Anything else (a client gone, a reaped round, a stream that stopped with no terminal) leaves it possibly still
     *  running upstream.
     *
     *  A stream the upstream finished is also read to its end. The chat and Responses translators stop at the
     *  upstream's last word and do not wait for the socket to close, which leaves the body's last bytes unread; read
     *  them (a few bytes, for a few ms at most) so the connection returns to the pool and the next round does not
     *  dial and handshake again. A stream the turn ended on purpose is not drained: what is still coming on it is not
     *  a tail. */
    private suspend fun streamEnded(drive: TurnDrive, resp: UpstreamResponse, outcome: TurnOutcome) {
        val bill = (outcome as? TurnOutcome.Success)?.usage
        val upstreamFinished = bill != null || (outcome as? TurnOutcome.Failure)?.cause?.providerReported == true
        if (upstreamFinished) drive.route?.finished(bill)
        drive.perf.mark(PerfKeys.STREAM_END)
        if (upstreamFinished) {
            val _ = resp.drainTail()
        }
    }
}

private const val REAPED = "round reaped by the idle watchdog"
