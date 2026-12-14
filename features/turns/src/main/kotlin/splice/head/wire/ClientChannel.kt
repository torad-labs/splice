// PORT-OF: splice/gateway/head/TurnDriver.kt (ClientChannel, TurnWiring.timedClientWrite,
// TurnDriver.launchClientPinger, the DELTA/START/PING frame prefixes, SSE_KEEPALIVE_COMMENT,
// CLIENT_PING_INTERVAL_MS) @ 86f1411 — invariants unchanged: the per-turn client write surface,
// moved to splice.head.wire (HD-24) — the package that already owns ImmediateSseWriter,
// SseEmitter, TurnTerminal, CollectingTerminal. timedClientWrite and launchClientPinger are one
// responsibility, not two: timedClientWrite flips clientGone on a failed frame write and the
// pinger flips it on a failed keepalive write — the same mechanism on the same three fields this
// data class holds, so both became member functions instead of free functions taking the fields as
// separate arguments.
//
// DETACHABLE (2026-09-05): a channel built with a [FrameRecording] belongs to a turn that must
// OUTLIVE its client — a compaction, which Claude Code aborts at 600 s of wall clock and retries
// byte-identically minutes later. On such a channel every frame is recorded as well as written,
// and a lost client (failed write, failed keepalive, or Ktor cancelling the call) DETACHES the
// channel instead of failing or cancelling the turn: no more bytes reach the socket, the turn runs
// on, and the recording answers the retry (TurnStreamer.driveDetachable, CompactionReplay). A
// channel with no recording behaves exactly as before — ordinary turns still cancel on a lost client.
//
// PACED (V4-456, 2026-10-01): a provider that sends a whole thinking summary in one read used to reach
// Claude Code in one frame. While a streaming turn's release loop runs ([launchPacer]), a visible delta
// arriving within a tick of the last one is held by [DeltaPacer], every later frame queues behind it,
// and the loop writes them out spread over a bounded window. A frame that starts a tool call or ends the
// message releases everything held at once (fix 2, 2026-10-26), so the tool starts and the turn ends the
// moment splice has that frame. Recording and trace still see every frame at the moment it is written
// here; only the socket write waits.
package splice.head.wire

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.util.Cancellables
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.head.live.LiveReply
import splice.head.observe.TurnObserverFrames
import splice.head.wire.observation.ClientDeliveryObservation
import splice.head.wire.observation.DeliveredFrame
import splice.upstream.Ticker
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// first_delta detection reads the frame prefix — the emitter's event name, not a literal
// stop-reason (L3 walls stay intact; this only OBSERVES the already-built frame).
private const val DELTA_FRAME_PREFIX = "event: content_block_delta"
private const val START_FRAME_PREFIX = "event: message_start"
private const val PING_FRAME_PREFIX = "event: ping"

// SSE comment keepalive: pure transport, invisible to SSE parsers (spec: lines starting
// with ':' are comments) — exists ONLY so a dead client fails a write promptly.
private const val SSE_KEEPALIVE_COMMENT = ": ping\n\n"

// The heartbeat: a REAL `ping` event on a wire that has been silent this many ticks (30 s at the
// 2 s tick). The comment above never reaches Claude Code's parser; a ping event does, and its
// query loop yields every one as progress, which is what re-arms the client's async-agent stall
// watchdog (600 s with no yielded event: 2.1.257 aborts the agent's turn and marks it failed —
// "no progress for 600s (stream watchdog did not recover)"). On 2026-09-05 two 11-12 minute Astra
// compactions each sent message_start and then nothing until the summary, and both sessions hung
// at exactly 600 s after it. The Anthropic API sends ping events on its own streams; the client
// counts up to 30 in a row as progress and, with its stream watchdog on (the default), all of
// them. Only ever written after message_start (SseEmitter.heartbeat), so the wire stays legal.
private const val HEARTBEAT_EVERY_TICKS = 15

/** The one frame the pinger may write for the turn: a `ping` event, after message_start only. */
internal fun interface Heartbeat {
    suspend operator fun invoke()
}

/** The HTTP status gate in front of a streaming turn's response. [open] answers 200 now, for a turn whose
 *  upstream round is already live, so there is no upstream status left to wait for. */
internal interface StatusGate {
    fun open()
}

// HEAD-008: 10s left a dead-without-FIN client (and the paid upstream stream + inflight
// slot behind it) undetected for up to 10s; tightened to 2s. Same mechanism, smaller tick.
internal const val NATIVE_CLIENT_PING_MS = 2_000L

// "the turn", not "compaction": since Nov 9, 2026 an ordinary non-stream turn detaches the same way, and its line in
// the log read "compaction continues detached" for a turn that compacted nothing.
private const val DETACHED_NOTE = "the turn continues detached; its answer is held for a retry"
private const val KEEPALIVE_FAILURE = "client connection closed while writing a keepalive"
private const val PACED_FAILURE = "client connection closed while writing a paced delta"

/** Who a background write names when it finds the client gone: the head, its log, the session if known; and how often
 *  the pinger that writes it ticks. */
internal data class LostClient(
    val headKey: String,
    val log: LogSink,
    val session: String? = null,
    /** The tick its pinger keeps: the native disconnect probe, or a shorter one a listener asked for. The heartbeat and
     *  its progress line stay at their own cadence, so a shorter tick only writes more keepalive comments. */
    val pingMs: Long = NATIVE_CLIENT_PING_MS,
)

/** Model accounting for a frame committed to the client: written, or held by the pacer. */
private object ModelAccounting {
    fun count(frame: String, perf: TurnPerf) {
        if (carriesContent(frame)) perf.add(PerfKeys.CONTENT_FRAMES_OUT, 1)
        // first_delta is when the MODEL's first token reached the client, so it cannot come before the first upstream
        // byte. A delta written before that one is splice's own (code mode writes the live exec script to the client
        // as a thinking block while the round is still being sent), and it is not the model's first token.
        val upstreamBegan = perf.hasMark(PerfKeys.FIRST_BYTE)
        if (frame.startsWith(DELTA_FRAME_PREFIX) && upstreamBegan) perf.markOnce(PerfKeys.FIRST_DELTA)
    }

    /** The structural turn-opening pair carries no content — see PerfKeys.CONTENT_FRAMES_OUT for
     *  why G5 must not count it as "the client saw output". */
    private fun carriesContent(frame: String): Boolean =
        !frame.startsWith(START_FRAME_PREFIX) && !frame.startsWith(PING_FRAME_PREFIX)
}

/** Per-turn client write surface: the immediate flush-per-frame writer, a mutex serializing the emitter
 *  vs the keepalive pinger, and the clientGone flag a failed write flips. A class, not a `data class`:
 *  it owns mutable atomic handoff state (clientGone/detached/socketFrames), which a value bundle's
 *  equals/hashCode/copy would compare by reference or silently share. */
internal class ClientChannel(
    val writer: ImmediateSseWriter,
    val writeMutex: Mutex,
    val clientGone: AtomicBoolean,
    /** Set for a turn that must outlive its client (a compaction): every frame is appended here as
     *  well as written, and a lost client detaches the channel instead of failing the turn. */
    val recording: FrameRecording? = null,
    /** V4-174: the turn's trace, when the head's is on: every frame written toward the client is
     *  handed to it beside the recording, the pinger's frames included, whether or not the socket
     *  still takes them. */
    val trace: TurnTrace? = null,
    /** Flipped once for good by [detachIfRecording]: writes are recorded, none reach the socket. */
    val detached: AtomicBoolean = AtomicBoolean(false),
    /** The HTTP status gate this channel sits behind; null for a channel whose status is already committed. */
    val statusGate: StatusGate? = null,
) {
    /** reply-stream (2026-11-19): the turn as its session's followers see it, when the head has the daemon's hub and
     *  the turn names a session; null taps nothing. Set once, before the first frame, by the one that builds the
     *  channel for its turn. Every frame bound for the client is handed to it beside [trace], detached or not. */
    var live: LiveReply? = null

    /** Frames that reached the socket: the pinger's silence gauge (unchanged tick after tick =
     *  a silent wire, time for a heartbeat). */
    val socketFrames = AtomicLong(0)

    /** Completes when a turn that outlives its client (a compaction) loses it: a held turn ends there, since no one
     *  waits for its answer (failure-handling slice 5). An ordinary turn's lost client cancels the turn instead. */
    val lost: CompletableDeferred<Unit> = CompletableDeferred()

    /** V4-456: holds a burst's deltas for [launchPacer]'s loop; inert until that loop runs. */
    private val pacer = DeltaPacer()
    private val bursts = ArrivalBursts()
    private val delivery = ClientDeliveryObservation()
    private var lastWriteMs: Long? = null
    private var pacingJob: Job? = null

    /** Client-side write instrumented: frame counts/bytes, first-frame/first-delta marks, and the
     *  summed write+flush time (a slow reader shows up as write_ms, not as fake stream time).
     *  A failed write flips [clientGone] BEFORE rethrowing — the translator's terminal decision
     *  reads it to classify the ending as ClientAbandoned instead of upstream truncation. The
     *  caller holds [writeMutex] around this call; it does not lock itself. */
    fun timedClientWrite(frame: String, perf: TurnPerf, clock: ElapsedClock, facts: DeltaFacts? = null) {
        write(frame, perf, clock, modelOutput = true, facts)
    }

    /** The KEEPALIVE PINGER's write: the heartbeat ping and splice's status line on a quiet wire.
     *  Recorded, written, and counted in frames and bytes exactly like any other frame — but never
     *  as model output. That distinction is load-bearing in three places, and the write PORT is
     *  what carries it, so nothing downstream has to recognise one of our frames after the fact:
     *  content_frames_out chooses the idle watchdog's tier (counting ours would judge a silent
     *  Astra turn against the 180 s mid-output cap instead of the 300 s first-output one, reaping
     *  the healthy turns 2026-09-05 already showed us reaping), it gates G5's pre-content reissue
     *  (counting ours would downgrade a retryable torn stream to a raw api_error), and first_delta
     *  is the instrument every latency diagnosis on this proxy starts from. All three stay the
     *  model's alone. */
    fun timedProgressWrite(frame: String, perf: TurnPerf, clock: ElapsedClock) {
        write(frame, perf, clock, modelOutput = false)
    }

    /** V4-456: a frame the [pacer] holds is COMMITTED — it leaves before anything written after it — so
     *  its model accounting happens here, at the hold. CONTENT_FRAMES_OUT is what forbids a pre-content
     *  reissue (SseRoundDriver), and a reissue behind a held delta would put two answers on one wire. */
    private fun write(
        frame: String,
        perf: TurnPerf,
        clock: ElapsedClock,
        modelOutput: Boolean,
        facts: DeltaFacts? = null,
    ) {
        recording?.append(frame)
        trace?.clientFrame(frame)
        live?.frame(frame)
        perf.observed?.let { TurnObserverFrames.frame(it, frame) }
        if (detached.get()) return
        // Read once, from the writer's own [facts] when it handed them over: burst accounting, pacing,
        // splitting and delivery observation share the same facts without decoding the frame again.
        val read = pacer.factsOf(frame, modelOutput, facts)
        if (read.shape == DeltaShape.ARRIVING) bursts.arrived(perf, clock())
        if (pacer.hold(frame, perf, modelOutput, clock(), read)) {
            if (modelOutput) ModelAccounting.count(frame, perf)
            return
        }
        // Frames still held go first, so the wire order stays the order they were written in: everything a
        // burst held when this frame starts a tool call or ends the message, or what a release loop that
        // stopped (a cancelled turn, a ticker that ended) left behind.
        pacer.takeAll(clock()).forEach { socketWrite(it.frame, it.perf, clock, it.modelOutput, it.facts) }
        if (socketWrite(frame, perf, clock, modelOutput, read)) {
            perf.maxCount(PerfKeys.OUT_HOLD_MAX_MS, 0)
            if (modelOutput) ModelAccounting.count(frame, perf)
        }
    }

    /** One frame onto the socket, counted as transport: true when it got there, false when the channel
     *  is (or just became) detached. An ordinary turn's lost client throws, after clientGone is set. */
    private fun socketWrite(
        frame: String,
        perf: TurnPerf,
        clock: ElapsedClock,
        modelOutput: Boolean,
        facts: DeltaFacts? = null,
    ): Boolean {
        if (detached.get()) return false
        val t = clock()
        // A dead client fails the write in three shapes, and none escapes as an unclassified fault:
        // clientGone is always set and the recording channel detaches instead of failing the turn. An
        // IOException from the engine write and an IllegalStateException from a channel Ktor already
        // closed come back from runCatchingCleanup. A response Ktor cancelled as its client left throws
        // a CancellationException instead: ktor-io rethrows a cancelled channel's cause to every later
        // write and keeps its type (CloseToken.wrapCause). That is no cancellation of this turn, since
        // the write never suspends, and a compaction whose drive wrote a frame in that moment used to
        // end there with nothing held for its retry (PR 468's loaded CI). Anything else escapes.
        val failure = try {
            Cancellables.runCatchingCleanup { writer.write(frame) }.exceptionOrNull()
        } catch (responseCancelled: CancellationException) {
            responseCancelled
        }
        if (failure != null) {
            clientGone.set(true)
            perf.observations?.finish(OutcomeTag.CLIENT_ABORT.wire)
            if (!detachIfRecording()) throw failure
            return false
        }
        val wroteAtMs = clock()
        val bytes = Utf8Length.of(frame) // bytes on the wire, not UTF-16 chars
        lastWriteMs?.let { perf.maxCount(PerfKeys.OUT_GAP_MAX_MS, wroteAtMs - it) }
        lastWriteMs = wroteAtMs
        socketFrames.incrementAndGet()
        perf.add(PerfKeys.WRITE_MS, wroteAtMs - t)
        perf.add(PerfKeys.FRAMES_OUT, 1)
        perf.add(PerfKeys.BYTES_OUT, bytes)
        perf.markOnce(PerfKeys.FIRST_FRAME)
        delivery.frame(
            perf.observations,
            DeliveredFrame(
                frame = frame,
                bytes = bytes,
                writeMs = wroteAtMs - t,
                model = modelOutput,
                knownDelta = facts?.knownDelta == true,
                contentKind = facts?.contentKind,
            ),
        )
        return true
    }

    /** V4-456: the turn's release loop. Wakes when the [pacer] first holds a frame, then releases what
     *  is due once a tick until nothing waits. Launched beside the pinger for a streaming turn only; a
     *  channel with no loop never holds a frame, so every other caller writes exactly as before. A
     *  release that fails on a lost client is the pinger's case: clientGone, then cancel the turn. */
    fun launchPacer(
        scope: CoroutineScope,
        turnJob: Job,
        ticker: Ticker,
        clock: ElapsedClock,
        lost: LostClient,
    ): Job {
        pacer.active = true
        return scope.launch {
            try {
                while (pacer.active) {
                    pacer.awaitSignal()
                    if (!releaseUntilEmpty(turnJob, ticker, clock, lost)) return@launch
                }
            } finally {
                pacer.active = false
            }
        }.also { pacingJob = it }
    }

    /** One wake's work: a release each tick until nothing waits. False when the loop has to stop — the
     *  ticker ended, or a release found the client gone (handled here, like a failed keepalive). */
    private suspend fun releaseUntilEmpty(
        turnJob: Job,
        ticker: Ticker,
        clock: ElapsedClock,
        lost: LostClient,
    ): Boolean {
        do {
            val waitedFrom = clock()
            if (!ticker.awaitTick(PACE_TICK_MS)) return false
            val late = (clock() - waitedFrom - PACE_TICK_MS).coerceAtLeast(0)
            val release = Cancellables.runCatchingCleanup { releaseDue(clock, late) }
            if (release.isFailure) {
                clientLost(turnJob, lost, PACED_FAILURE)
                return false
            }
        } while (release.getOrThrow())
        return true
    }

    /** Writes this tick's due frames under writeMutex; true while frames still wait. [lateMs] is how far the tick
     *  ran past its schedule, charged to each turn it released frames for: a daemon starved of CPU delays
     *  every tick, a provider burst does not. */
    private suspend fun releaseDue(clock: ElapsedClock, lateMs: Long): Boolean = writeMutex.withLock {
        pacer.due(clock()).forEach {
            socketWrite(it.frame, it.perf, clock, it.modelOutput, it.facts)
            it.perf.maxCount(PerfKeys.OUT_TICK_LATE_MAX_MS, lateMs)
        }
        pacer.stillHeld()
    }

    /** The turn's last frame is written: let the loop release what it holds, at its pace (bounded by the
     *  pacing window), then stop it — at once when nothing is held, so an ordinary turn's response closes
     *  without waiting a tick. Whatever a loop that ended early left behind goes out now, in order; a
     *  failure here is the lost client the turn's own writes already reported, so it is discarded. */
    suspend fun finishPacing(pacing: Job? = pacingJob, clock: ElapsedClock) {
        if (pacing == null) return
        pacer.finish()
        if (writeMutex.withLock { pacer.stillHeld() }) pacing.join() else pacing.cancel()
        HandledFailures.recordResult(
            Cancellables.runCatchingCleanup {
                writeMutex.withLock {
                    pacer.takeAll(
                        clock(),
                    ).forEach { socketWrite(it.frame, it.perf, clock, it.modelOutput, it.facts) }
                }
            },
            "client_channel.finish_pacing",
        )
        if (pacingJob === pacing) pacingJob = null
    }

    /** Stop writing to the socket for good; the turn runs on and the recording stands in for the
     *  client. False — and nothing changes — for a channel without a recording, so every caller
     *  that only DETECTS the loss (a failed write or ping, Ktor's cancel of the call) keeps failing
     *  or cancelling an ordinary turn exactly as before. Idempotent. */
    fun detachIfRecording(): Boolean {
        if (recording == null) return false
        clientGone.set(true)
        detached.set(true)
        lost.complete(Unit)
        return true
    }

    /** Nobody reads this turn's answer any more: the client left and no recording stands in for it. [clientGone]
     *  alone says only that the socket is lost, which a detached compaction also is while its recording still
     *  reads every frame for the retry; a round that fails there is an upstream failure to carry on from, not a
     *  client that abandoned the turn. */
    val readerGone: Boolean get() = clientGone.get() && !detached.get()

    /** DR-93 (redo): the turn-finally flush, quiet BY CONTRACT. On a dead socket the flush itself
     *  throws (IOException from the engine write, IllegalStateException from a closed channel),
     *  and inside a finally that throw REPLACES the in-flight CancellationException or the turn's
     *  real failure — hiding the causal fault from the Ktor pipeline. The flush is redundant
     *  idempotent cleanup (terminal frames force-flush already), so its failure is discarded with
     *  a stated reason; cancellation still propagates (runCatchingCleanup rethrows it by
     *  contract). The kt-turn-finally-flush-quietly wall keeps head/ off the raw flush. */
    fun flushQuietly() {
        HandledFailures.recordResult(
            Cancellables.runCatchingCleanup { writer.flush() },
            "client_channel.flush_quietly",
        )
    }

    // Client-liveness pinger: an SSE COMMENT (spec-legal, ignored by every parser) every interval.
    // With NO downstream writes flowing (headers-wait on a long prefill, retry backoff, thinking
    // pause) a dead client is otherwise invisible — the disconnect load test measured slots pinned
    // for the whole watchdog budget, and the 2026-07-19 429 storm stacked ~650 zombie turns whose
    // clients had re-sent minutes earlier. Whole-turn scope (driveOneTurn), NOT per-attempt.
    // A failed ping flips clientGone and cancels just the turn.
    // HD-20: the CoroutineScope receiver became [scope], the first parameter. The scope passed at
    // the call site is still driveOneTurn's withContext(turnJob) scope — the pinger's whole-turn
    // lifetime and cancellation parentage are unchanged.

    /** Collect-path liveness sink (HD-29): flip [clientGone] and cancel the turn. No bytes
     *  written — the stream path's failed write/ping is the sibling; this is what a
     *  connection-closed signal (Netty closeFuture) calls. */
    fun connectionClosed(turnJob: Job) {
        clientGone.set(true)
        turnJob.cancel()
    }

    fun launchClientPinger(
        scope: CoroutineScope,
        turnJob: Job,
        ticker: Ticker,
        lost: LostClient,
        heartbeat: Heartbeat = Heartbeat {},
    ): Job =
        scope.launch {
            val pingMs = lost.pingMs
            val heartbeatEvery = (HEARTBEAT_EVERY_TICKS * NATIVE_CLIENT_PING_MS + pingMs - 1) / pingMs
            var seenFrames = socketFrames.get()
            var silentTicks = 0
            while (isActive) {
                // HD-19: the ping cadence is a named Ticker, not a bare delay. ProcessTicker always
                // returns true, so this loop is exactly as unbounded as before; a test can wire a
                // ticker that paces N pings instantly and then stops the loop.
                if (!ticker.awaitTick(pingMs)) return@launch
                if (detached.get()) {
                    // A frame write detached the channel before this tick: the one log line for it.
                    val note = "client gone (${who(lost.session)}a frame write failed); $DETACHED_NOTE"
                    lost.log("[${lost.headKey}] $note\n")
                    return@launch
                }
                val frames = socketFrames.get()
                if (frames != seenFrames) {
                    seenFrames = frames
                    silentTicks = 0
                } else {
                    silentTicks += 1
                }
                // A dead client fails the keepalive in the same two shapes as the frame write; the
                // heartbeat rides timedClientWrite, so its failure surfaces here too.
                // runCatchingCleanup rethrows cancellation by contract, so a cancelled pinger is
                // never misread as a dead client.
                val pingFailure = Cancellables.runCatchingCleanup {
                    if (silentTicks >= heartbeatEvery) {
                        // Outside writeMutex: the heartbeat is an emitter frame and takes the lock
                        // itself on the way through timedClientWrite (a non-reentrant Mutex).
                        silentTicks = 0
                        heartbeat()
                        // The heartbeat is itself a socket frame: consume it, or the next tick
                        // reads it as client traffic and the cadence drifts to 16 ticks.
                        seenFrames = socketFrames.get()
                    } else {
                        writeMutex.withLock {
                            val started = delivery.elapsedMs()
                            writer.write(SSE_KEEPALIVE_COMMENT)
                            delivery.keepalive(SSE_KEEPALIVE_COMMENT, started)
                        }
                    }
                }.exceptionOrNull()
                if (pingFailure != null) {
                    clientLost(turnJob, lost, KEEPALIVE_FAILURE)
                    return@launch
                }
            }
        }

    /** A background write (a keepalive, a paced release) found the client gone: the pinger's and the
     *  pacer's one handler. [cause] names the write that failed, never Ktor's message-free exception
     *  class or its unsafe text. */
    private fun clientLost(turnJob: Job, lost: LostClient, cause: String) {
        clientGone.set(true)
        delivery.abandoned()
        if (detachIfRecording()) {
            lost.log("[${lost.headKey}] client gone (${who(lost.session)}$cause); $DETACHED_NOTE\n")
        } else {
            lost.log("[${lost.headKey}] client gone (${who(lost.session)}$cause); cancelling turn\n")
            turnJob.cancel()
        }
    }

    private fun who(session: String?): String = session?.let { "session $it, " } ?: ""
}
