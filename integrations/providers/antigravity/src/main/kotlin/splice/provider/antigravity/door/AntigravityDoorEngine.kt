// NEW: desktop-antigravity (door chat). Bounded pool of `agy acp` sessions backing Claude Desktop
// Chat requests arriving at Splice's HTTP `/door/v1/messages`. Keeps conversations warm across
// turns (including tool_use -> tool_result pause-and-resume), evicts idle sessions, and closes
// every child process cleanly on daemon shutdown.
package splice.provider.antigravity.door

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.provider.antigravity.agyCommand

/** A tool the gateway answers on the active prompt rather than sending back to the client. */
public fun interface DoorToolHandler {
    public suspend fun answer(input: JsonObject): DoorToolAnswer
}

public data class DoorToolAnswer(val text: String, val error: Boolean)

/** Streaming output sink for one HTTP turn driven by [AntigravityDoorEngine]. */
public interface DoorAgySink {
    public val localTools: Map<String, DoorToolHandler> get() = emptyMap()

    public suspend fun onThinking(text: String)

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
    ) : DoorAgyTurnResult()

    /** [signedOut]: the turn failed because agy is signed in to no Google account, which the person fixes with
     *  `agy acp --login`. */
    public data class Failed(val message: String, val signedOut: Boolean = false) : DoorAgyTurnResult()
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
) : AutoCloseable {
    private val poolLock = Any()
    private val sessions = LinkedHashMap<String, PooledSession>()
    private var closed = false

    /** Runs one Anthropic Messages request against a pooled `agy acp` session. */
    public suspend fun serve(
        request: JsonObject,
        upstreamModel: String,
        sink: DoorAgySink,
        sessionHint: String? = null,
    ): DoorAgyTurnResult = withTurn(request, upstreamModel, sessionHint, sink.localTools.keys) { turn ->
        when (turn) {
            is DoorAgyDispatch.Ready -> turn.run(sink)
            is DoorAgyDispatch.Overflow -> DoorAgyTurnResult.Failed("Gemini prompt is too long: ${turn.bytes} bytes")
        }
    }

    /** Keep the same reservation from sizing through dispatch. Eviction between two lookups
     *  could turn a short continuation into a large replay. */
    public suspend fun <T> withTurn(
        request: JsonObject,
        upstreamModel: String,
        sessionHint: String?,
        localTools: Set<String>,
        respond: DoorAgyResponder<T>,
    ): T {
        val ask = DoorAgyRequestParser.parse(request, upstreamModel, sessionHint, localTools)
        val entry = when (val acquired = acquire(ask)) {
            is AcquireResult.Acquired -> acquired.entry
            AcquireResult.Closed -> return respond(failed("antigravity door engine is closed"))
            AcquireResult.Busy -> return respond(failed("antigravity door session pool is busy ($maxSessions active)"))
        }
        return try {
            respond(entry.session.dispatch(ask))
        } finally {
            release(ask.conversationKey, entry)
        }
    }

    private fun failed(reason: String): DoorAgyDispatch.Ready =
        DoorAgyDispatch.Ready { DoorAgyTurnResult.Failed(reason) }

    override fun close() {
        val toClose = synchronized(poolLock) {
            if (closed) return
            closed = true
            val entries = sessions.values.toList()
            sessions.clear()
            entries.forEach { it.retired = true }
            entries.map { it.session }
        }
        closeAll(toClose)
    }

    private fun acquire(ask: DoorAgyAsk): AcquireResult {
        val first = reserve(ask, candidate = null)
        val finalStep = if (first != AcquireStep.NeedCreate) {
            first
        } else {
            reserve(ask, DoorAgySession(agy, scope, io, log, ask.tools, clock))
        }
        return when (finalStep) {
            is AcquireStep.Acquired -> AcquireResult.Acquired(finalStep.entry)
            AcquireStep.Closed -> AcquireResult.Closed
            AcquireStep.Busy, AcquireStep.NeedCreate -> AcquireResult.Busy
        }
    }

    private fun reserve(ask: DoorAgyAsk, candidate: DoorAgySession?): AcquireStep {
        val toClose = mutableListOf<DoorAgySession>()
        val step = synchronized(poolLock) {
            reserveLocked(ask, candidate, toClose)
        }
        closeAll(toClose)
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
        return when {
            existing != null && existing.continues(ask) -> {
                existing.inFlight += 1
                candidate?.let { toClose += it }
                AcquireStep.Acquired(existing)
            }
            else -> {
                if (existing != null) retireLocked(ask.conversationKey, existing, toClose)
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
            AcquireStep.Busy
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
        while (sessions.size >= maxSessions) {
            val oldestKey = sessions.entries
                .filter { it.value.inFlight == 0 }
                .minByOrNull { it.value.session.lastUsedMs }
                ?.key ?: return false
            val removed = sessions.remove(oldestKey) ?: return false
            removed.retired = true
            toClose += removed.session
        }
        return true
    }

    private fun release(key: String, entry: PooledSession) {
        val toClose = synchronized(poolLock) {
            entry.inFlight = (entry.inFlight - 1).coerceAtLeast(0)
            if (closed || entry.isDisposable()) {
                if (sessions[key] === entry) sessions.remove(key)
                entry.retired = true
                if (entry.inFlight == 0) entry.session else null
            } else {
                null
            }
        }
        toClose?.close()
    }

    private fun closeAll(toClose: List<DoorAgySession>) {
        toClose.forEach { it.close() }
    }

    private class PooledSession(val session: DoorAgySession) {
        // Guarded by poolLock.
        var inFlight: Int = 0
        var retired: Boolean = false

        /** Whether [ask] goes on from where this session stands, which is known only between its turns. */
        fun continues(ask: DoorAgyAsk): Boolean = inFlight == 0 && !session.needsFreshSession(ask)

        fun isDisposable(): Boolean = retired || session.dead

        fun isEvictable(now: Long, idleTtlMs: Long): Boolean =
            inFlight == 0 && (session.dead || now - session.lastUsedMs > idleTtlMs)
    }

    private sealed class AcquireStep {
        data class Acquired(val entry: PooledSession) : AcquireStep()
        data object NeedCreate : AcquireStep()
        data object Closed : AcquireStep()
        data object Busy : AcquireStep()
    }

    private sealed class AcquireResult {
        data class Acquired(val entry: PooledSession) : AcquireResult()
        data object Closed : AcquireResult()
        data object Busy : AcquireResult()
    }
}

// why: bounds concurrent child `agy acp` processes kept warm across active Desktop Chat tabs.
private const val DEFAULT_MAX_SESSIONS = 8

// why: evicts idle chat sessions after 10 minutes so dormant conversations do not leak agy processes.
private const val DEFAULT_IDLE_TTL_MS = 10 * 60_000L
