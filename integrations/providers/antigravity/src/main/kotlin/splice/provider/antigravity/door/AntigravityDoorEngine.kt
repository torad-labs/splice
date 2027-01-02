// NEW: desktop-antigravity (door chat). Bounded pool of `agy acp` sessions backing Claude Desktop
// Chat requests arriving at Splice's HTTP `/door/v1/messages`. Keeps conversations warm across
// turns (including tool_use -> tool_result pause-and-resume), evicts idle sessions, and closes
// every child process cleanly on daemon shutdown.
package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import splice.core.prompt.ParagraphStrip
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.provider.antigravity.AGY_PROMPT_TOO_LONG_PREFIX
import splice.provider.antigravity.AgentStarted
import splice.provider.antigravity.AgyKeyring
import splice.provider.antigravity.agyCommand
import java.nio.file.Path
import kotlin.time.Duration

/** Writes and flushes one Door HTTP response while handover drain stays open for it. */
public fun interface DoorResponseWriter<T> {
    public suspend operator fun invoke(): T
}

/** A tool the gateway answers on the active prompt rather than sending back to the client. */
public fun interface DoorToolHandler {
    public suspend fun answer(input: JsonObject): DoorToolAnswer
}

public data class DoorToolAnswer(val text: String, val error: Boolean)

/** Streaming output sink for one HTTP turn driven by [AntigravityDoorEngine]. */
public interface DoorAgySink {
    public val localTools: Map<String, DoorToolHandler> get() = emptyMap()

    public suspend fun onThinking(text: String)

    /** The caller reads this turn as it arrives and so sees each [onNotice]. Only a live turn waits out a rate
     *  limit: a collected one would wait in silence until its client gave up and sent it again. */
    public val live: Boolean get() = true

    /** Gateway progress, separate from model output and conversation history. */
    public suspend fun onNotice(text: String) {}

    public suspend fun onText(text: String)

    public suspend fun onToolUse(id: String, name: String, inputJson: String)
}

/** Terminal result of one HTTP turn driven by [AntigravityDoorEngine]. */
public sealed class DoorAgyTurnResult {
    public data class Completed(
        val hasToolUse: Boolean,
        val incomplete: Boolean,
        val inputTokens: Long,
        val outputTokens: Long,
        val cachedReadTokens: Long? = null,
        val cachedWriteTokens: Long? = null,
        val measuredInput: Boolean = !hasToolUse && inputTokens > 0,
        val measuredOutput: Boolean = !hasToolUse && outputTokens > 0,
        val interrupted: Boolean = false,
    ) : DoorAgyTurnResult() {
        internal val finalAnswer: Boolean get() = !hasToolUse && !incomplete
    }

    /** [signedOut]: the turn failed because agy is signed in to no Google account, which the person fixes with
     *  `agy acp --login`. [limited]: Google was still limiting requests after every wait the turn gets, or at
     *  once for a turn that is not [DoorAgySink.live]. */
    public data class Failed(
        val message: String,
        val signedOut: Boolean = false,
        val limited: Boolean = false,
        val invalidRequest: Boolean = false,
        val recoverySpent: Boolean = false,
        val quotaReset: Duration? = null,
        val summarySuperseded: Boolean = false,
    ) : DoorAgyTurnResult()
}

/** Pooled `agy acp` turn engine for Claude Desktop Chat requests through Splice's door. */
public class AntigravityDoorEngine(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val log: LogSink,
    private val agy: List<String> = agyCommand,
    private val maxSessions: Int = DEFAULT_MAX_SESSIONS,
    private val idleTtlMs: Long = DEFAULT_IDLE_TTL_MS,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val resumeDir: Path? = null,
    home: Path? = null,
    private val started: AgentStarted = AgentStarted {},
    private val limitWaits: List<Duration> = doorLimitWaits,
    private val systemStrip: ParagraphStrip? = null,
) : AutoCloseable {
    private val summaries = DoorSummary()
    private val poolLock = Any()
    private val receipts = DoorReceiptRecovery(resumeDir)
    private val sessions = LinkedHashMap<String, PooledSession>()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()
    private var closed = false
    private var retiring = false
    private val keyring = home?.let { AgyKeyring(it, log) }
    private var turns = 0
    private var drained = CompletableDeferred(Unit)

    /** Retire idle owners before releasing the daemon lock. Active replies retain their ACP readers. */
    public fun retire(): Int {
        val idle = synchronized(poolLock) {
            retiring = true
            val keys = sessions.filterValues { it.inFlight == 0 }.keys.toList()
            keys.mapNotNull { sessions.remove(it)?.session }
        }
        idle.forEach(DoorAgySession::close)
        return synchronized(poolLock) { turns }
    }

    public suspend fun drain(withinMs: Long) {
        val done = synchronized(poolLock) { drained }
        withTimeoutOrNull(withinMs) { done.await() }
    }

    /** Hold the handover drain open until an HTTP response using this engine finishes writing and flushing. */
    public suspend fun <T> holdResponse(write: DoorResponseWriter<T>): T {
        synchronized(poolLock) {
            if (turns++ == 0) drained = CompletableDeferred()
        }
        return try {
            write()
        } finally {
            val done = synchronized(poolLock) { if (--turns == 0) drained else null }
            done?.complete(Unit)
        }
    }

    /** Return only an unambiguous, live, authenticated main request. A thread, auxiliary request,
     * pooled idle process or shared conversation prefix confers no ownership. */
    public fun inputFor(session: String): DoorInput? = inputsFor(session).singleOrNull()

    public fun inputsFor(session: String): List<DoorInput> = synchronized(poolLock) {
        // A paused prompt has no HTTP reader, but still owns its signed corrections.
        sessions.values.asSequence().filterNot { it.isDisposable() }
            .mapNotNull { it.session.input }.filter { it.session == session }.toList()
    }

    /** Runs one Anthropic Messages request against a pooled `agy acp` session. */
    public suspend fun serve(
        request: JsonObject,
        upstreamModel: String,
        sink: DoorAgySink,
        sessionHint: String? = null,
        compaction: Boolean = false,
        auxiliary: Boolean = false,
        desktopInput: Boolean = false,
    ): DoorAgyTurnResult =
        withTurn(
            request,
            upstreamModel,
            DoorTurnScope(sessionHint, sink.localTools.keys, compaction, auxiliary, desktopInput),
        ) { turn ->
            when (turn) {
                is DoorAgyDispatch.Ready -> turn.run(sink)
                is DoorAgyDispatch.Overflow ->
                    DoorAgyTurnResult.Failed("$AGY_PROMPT_TOO_LONG_PREFIX: ${turn.bytes} bytes")
            }
        }

    /** Keep the same reservation from sizing through dispatch. Eviction between two lookups
     *  could turn a short continuation into a large replay. */
    public suspend fun <T> withTurn(
        request: JsonObject,
        upstreamModel: String,
        turn: DoorTurnScope = DoorTurnScope(),
        respond: DoorAgyResponder<T>,
    ): T {
        val ask = DoorAgyRequestParser.read(request, upstreamModel, turn, systemStrip)
            ?: return respond(
                DoorAgyDispatch.Ready {
                    DoorAgyTurnResult.Failed("Expected message content in messages[].content.", invalidRequest = true)
                },
            )
        return holdResponse {
            when {
                ask.textOnlySummary -> {
                    // The flattened prompt retains the result, its source and the instruction.
                    // A summary copies evidence. Only a real callback can settle the live mailbox.
                    val summary = ask.copy(
                        tools = emptyList(),
                        trailingToolResults = emptyList(),
                        besideResults = emptyList(),
                    )
                    val owner = reserveSummary(turn, ask, summary)
                    when (owner) {
                        null -> serveAuxiliary(summaries.cold(request, summary), respond, reportBinding(turn, ask))
                        else -> drive(owner, summary, respond)
                    }
                }
                turn.compaction || turn.auxiliary -> serveAuxiliary(ask, respond)
                else -> serveReserved(ask, respond)
            }
        }
    }

    /** Reserve and retire in one operation. Never wait for a busy chat or send a second
     * copy on failure. Release closes the pre-boundary owner even on cancellation. */
    private fun reserveSummary(turn: DoorTurnScope, ask: DoorAgyAsk, summary: DoorAgyAsk): PooledSession? =
        synchronized(poolLock) {
            if (ask.trailingToolResults.isNotEmpty()) return null
            val entry = sessions[ask.conversationKey] ?: return null
            if (!entry.idle || entry.isDisposable()) return null
            if (!entry.session.reserveSummary(turn.sessionHint, ask, summary)) return null
            entry.inFlight = 1
            entry.retired = true
            entry
        }

    /** A compactor can copy the tool reply without returning it to the waiting reader.
     * Keep the callback valid until the same client actually uses the new opening. */
    private fun reportBinding(turn: DoorTurnScope, ask: DoorAgyAsk): SummaryReceipt? {
        val client = turn.sessionHint ?: return null
        val ids = ask.trailingToolResults.map { it.toolUseId }.toSet()
        if (ids.isEmpty() || ids.size != ask.trailingToolResults.size) return null
        val binding = synchronized(poolLock) {
            sessions[ask.conversationKey]?.bindReport(client, ids)
        } ?: return null
        // A callback or a new reservation clears the binding. The compactor cannot
        // attach this answer to a replacement process even if it finishes late.
        return SummaryReceipt { answer ->
            val digest = summaries.generated(answer) ?: return@SummaryReceipt
            synchronized(poolLock) { binding.digests.add(digest) }
        }
    }

    private fun retireAdopted(ask: DoorAgyAsk) {
        val client = ask.clientSession ?: return
        val digest = ask.adoptedSummary ?: return
        val closing = mutableListOf<DoorAgySession>()
        synchronized(poolLock) {
            val match = sessions.entries.singleOrNull {
                it.value.report?.matches(client, digest) == true
            } ?: return
            val entry = match.value
            if (match.key == ask.conversationKey || entry.inFlight != 0) return
            val binding = entry.report ?: return
            if (entry.session.sealReport(binding.ids)) retireLocked(match.key, entry, closing)
        }
        closing.forEach(DoorAgySession::close)
    }

    private suspend fun <T> serveAuxiliary(
        ask: DoorAgyAsk,
        respond: DoorAgyResponder<T>,
        onSummary: SummaryReceipt? = null,
    ): T {
        if (synchronized(poolLock) { closed }) return respond(failed("antigravity door engine is closed"))
        return DoorAgySession(
            agy, scope, io, log, ask.tools, clock, keyring = keyring, started = started, limitWaits = limitWaits,
            onSummary = onSummary,
        ).use {
            respond(it.dispatch(ask))
        }
    }

    private suspend fun <T> serveReserved(ask: DoorAgyAsk, respond: DoorAgyResponder<T>): T {
        retireAdopted(ask)
        val entry = when (val acquired = acquire(ask)) {
            is AcquireResult.Acquired -> acquired.entry
            AcquireResult.Closed -> return respond(failed("antigravity door engine is closed"))
        }
        return drive(entry, ask, respond)
    }

    private suspend fun <T> drive(entry: PooledSession, ask: DoorAgyAsk, respond: DoorAgyResponder<T>): T {
        return try {
            respond(entry.session.dispatch(ask))
        } finally {
            try {
                entry.session.responseFinished()
            } finally {
                release(ask.conversationKey, entry)
            }
        }
    }

    private fun failed(reason: String): DoorAgyDispatch.Ready =
        DoorAgyDispatch.Ready { DoorAgyTurnResult.Failed(reason) }

    override fun close() {
        var toWake: List<CompletableDeferred<Unit>> = emptyList()
        val toClose = synchronized(poolLock) {
            if (closed) return
            closed = true
            toWake = waiters.toList()
            waiters.clear()
            val entries = sessions.values.toList()
            sessions.clear()
            entries.forEach { it.retired = true }
            entries.map { it.session }
        }
        toClose.forEach(DoorAgySession::close)
        toWake.forEach { it.complete(Unit) }
    }

    private suspend fun acquire(ask: DoorAgyAsk): AcquireResult {
        var candidate: DoorAgySession? = null
        while (true) {
            when (val step = reserve(ask, candidate)) {
                is AcquireStep.Acquired -> return AcquireResult.Acquired(step.entry)
                AcquireStep.Closed -> return AcquireResult.Closed
                AcquireStep.NeedCreate ->
                    candidate = DoorAgySession(
                        agy, scope, io, log, ask.tools, clock, resumeDir, keyring, receipts, started, limitWaits,
                    )
                is AcquireStep.Wait -> {
                    candidate = null
                    awaitSlot(step.waiter)
                }
            }
        }
    }

    private suspend fun awaitSlot(waiter: CompletableDeferred<Unit>) {
        try {
            waiter.await()
        } finally {
            synchronized(poolLock) { waiters.remove(waiter) }
        }
    }

    private fun reserve(ask: DoorAgyAsk, candidate: DoorAgySession?): AcquireStep {
        val toClose = mutableListOf<DoorAgySession>()
        val step = synchronized(poolLock) {
            reserveLocked(ask, candidate, toClose).also {
                if (it is AcquireStep.Acquired) {
                    it.entry.report = null
                    it.entry.session.reserved(ask)
                }
            }
        }
        toClose.forEach(DoorAgySession::close)
        return step
    }

    private fun reserveLocked(
        ask: DoorAgyAsk,
        candidate: DoorAgySession?,
        toClose: MutableList<DoorAgySession>,
    ): AcquireStep {
        if (closed) {
            candidate?.let { toClose += it }
            return AcquireStep.Closed
        }
        evictExpiredLocked(clock(), toClose)
        val existing = sessions[ask.conversationKey]
            ?: return allocateSlotLocked(ask.conversationKey, candidate, toClose)
        return when {
            existing.inFlight > 0 -> {
                existing.session.interruptFor(ask)
                candidate?.let { toClose += it }
                val waiter = CompletableDeferred<Unit>()
                waiters.addLast(waiter)
                AcquireStep.Wait(waiter)
            }
            existing.continues(ask) -> {
                existing.inFlight += 1
                candidate?.let { toClose += it }
                AcquireStep.Acquired(existing)
            }
            else -> {
                retireLocked(ask.conversationKey, existing, toClose)
                allocateSlotLocked(ask.conversationKey, candidate, toClose)
            }
        }
    }

    private fun allocateSlotLocked(
        key: String,
        candidate: DoorAgySession?,
        toClose: MutableList<DoorAgySession>,
    ): AcquireStep = when {
        !makeRoomLocked(toClose) -> {
            candidate?.let { toClose += it }
            val waiter = CompletableDeferred<Unit>()
            waiters.addLast(waiter)
            AcquireStep.Wait(waiter)
        }
        candidate == null -> AcquireStep.NeedCreate
        else -> {
            val entry = PooledSession(candidate).apply { inFlight = 1 }
            sessions[key] = entry
            AcquireStep.Acquired(entry)
        }
    }

    private fun evictExpiredLocked(now: Long, toClose: MutableList<DoorAgySession>) {
        val expired = sessions.entries
            .filter { (_, entry) -> entry.isEvictable(now, idleTtlMs) }
            .map { it.key }
        expired.forEach { key ->
            val removed = sessions.remove(key) ?: return@forEach
            val reason = if (removed.session.dead) "child exited" else "idle"
            log("[antigravity] door evicted: $reason\n")
            removed.retired = true
            toClose += removed.session
        }
    }

    private fun retireLocked(key: String, entry: PooledSession, toClose: MutableList<DoorAgySession>) {
        if (sessions[key] === entry) sessions.remove(key)
        entry.retired = true
        if (entry.inFlight == 0) toClose += entry.session
    }

    private fun makeRoomLocked(toClose: MutableList<DoorAgySession>): Boolean {
        // A paused mailbox owns a live prompt. Let another chat borrow its slot until the result returns.
        // Once callbacks finish, trim the extra idle entries on the next admission.
        while (sessions.size >= maxSessions) {
            val oldestKey = sessions.entries
                .filter { it.value.idle }
                .minByOrNull { it.value.session.lastUsedMs }
                ?.key ?: return sessions.count { it.value.inFlight > 0 } < maxSessions
            val removed = sessions.remove(oldestKey) ?: return false
            log("[antigravity] door evicted: capacity\n")
            removed.retired = true
            toClose += removed.session
        }
        return true
    }

    private fun release(key: String, entry: PooledSession) {
        var toWake: List<CompletableDeferred<Unit>> = emptyList()
        val toClose = synchronized(poolLock) {
            entry.inFlight = (entry.inFlight - 1).coerceAtLeast(0)
            if (entry.inFlight == 0 && waiters.isNotEmpty()) {
                toWake = waiters.toList()
                waiters.clear()
            }
            if (retiring || entry.isDisposable()) {
                if (sessions[key] === entry) sessions.remove(key)
                entry.retired = true
                if (entry.inFlight == 0) entry.session else null
            } else {
                null
            }
        }
        toClose?.close()
        toWake.forEach { it.complete(Unit) }
    }

    private class ReportBinding(private val client: String, val ids: Set<String>) {
        // Overlapping compactors can return different valid summaries of this batch.
        val digests = mutableSetOf<String>()

        fun matches(owner: String, body: String): Boolean = client == owner && body in digests
    }

    private class PooledSession(val session: DoorAgySession) {
        // Guarded by poolLock.
        var report: ReportBinding? = null
        var inFlight: Int = 0
        var retired: Boolean = false

        /** Whether [ask] goes on from where this session stands, which is known only between its turns: ask it of a
         *  session with none in flight. */
        fun continues(ask: DoorAgyAsk): Boolean = !session.needsFreshSession(ask)

        fun bindReport(client: String, ids: Set<String>): ReportBinding? {
            if (session.input?.session != client || session.pausedReadIds != ids) return null
            return report?.takeIf { it.ids == ids } ?: ReportBinding(client, ids).also { report = it }
        }

        fun isDisposable(): Boolean = retired || session.dead

        val idle: Boolean get() = inFlight == 0 && !session.awaitingTool

        fun isEvictable(now: Long, idleTtlMs: Long): Boolean =
            (inFlight == 0 && session.dead) || (idle && now - session.lastUsedMs > idleTtlMs)
    }

    private sealed class AcquireStep {
        data class Acquired(val entry: PooledSession) : AcquireStep()
        data object NeedCreate : AcquireStep()
        data object Closed : AcquireStep()
        data class Wait(val waiter: CompletableDeferred<Unit>) : AcquireStep()
    }

    private sealed class AcquireResult {
        data class Acquired(val entry: PooledSession) : AcquireResult()
        data object Closed : AcquireResult()
    }
}

// why: bounds concurrent child `agy acp` processes kept warm across active Desktop Chat tabs.
private const val DEFAULT_MAX_SESSIONS = 8

// why: evicts idle chat sessions after 10 minutes so dormant conversations do not leak agy processes.
private const val DEFAULT_IDLE_TTL_MS = 10 * 60_000L
