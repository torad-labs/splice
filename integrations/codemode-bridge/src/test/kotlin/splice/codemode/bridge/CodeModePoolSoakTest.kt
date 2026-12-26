package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import splice.codemode.bridge.state.lease.CodeModeCellLease
import splice.codemode.bridge.state.lease.CodeModeSessionAlive
import splice.codemode.bridge.state.lease.CodeModeSessionIdle
import splice.core.client.AgentConversationKey
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.util.ElapsedClock
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.failure.CodeModeCapacityException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Dec 16, 04:58-05:11 CT: 56 parked native cells, none executing, held the whole 32 GiB budget and every new GPT
 * script failed with "code-mode runtime failed to start". Simulated hours of a day like that one: seats that live all
 * day and run scripts, subagents under them that park a script and vanish, sessions that end, and headless clients
 * that never register. No new script is refused while a parked callback holds a cell, a returning seat reads either
 * its script's own result or why its paused program was reclaimed, and no live seat loses its values.
 */
class CodeModePoolSoakTest : CodeModeBridgeTestSupport() {
    private val clock = MutableClock(START_MS)
    private var runtime = ValueKeepingRuntime(capacity = POOL_CELLS)
    private val liveness = mutableMapOf<String, Boolean>()
    private val atPrompt = mutableSetOf<String>()
    private val refusals = mutableListOf<String>()
    private val seatKeys = mutableMapOf<String, String>()
    private val endedKeys = mutableSetOf<String>()
    private var calls = 0
    private var soakMinute = 0
    private val pendingSeatResults = mutableMapOf<String, Pair<String, String>>()
    private val endsAt = mutableMapOf<String, Int>()
    private var finished = 0
    private var toldReclaimed = 0

    @Test
    fun `two hours of seats, vanishing subagents and ended sessions never refuse a script while a cell is parked`() =
        runTest { soak(SCALED_MINUTES) }

    /** The whole six hours, run on request: SPLICE_SOAK_FULL=1. */
    @Test
    @EnabledIfEnvironmentVariable(named = "SPLICE_SOAK_FULL", matches = "1")
    fun `six hours of the same day never refuse a script while a cell is parked`() = runTest { soak(FULL_MINUTES) }

    @Test
    fun `a full pool takes a live session's subagent cell before the session's own older one`() = runTest {
        runtime = ValueKeepingRuntime(capacity = 2)
        val manager = pool()
        try {
            liveness += listOf("seat" to true, "other" to true)
            start(manager, "seat", "seat/main")
            clock.now += 1.minutes.inWholeMilliseconds
            start(manager, "seat", "seat/agent", agent = "agent-1")
            clock.now += 1.minutes.inWholeMilliseconds
            start(manager, "other", "other/main")
            assertEquals(emptyList<String>(), refusals)
            assertEquals(listOf(false, true, false), runtime.cells.map { it.closed })
        } finally {
            manager.onHeadStop()
        }
    }

    /** #1100 protected live owners so a seat parked at its prompt would not silently lose its state. When every
     *  other cell is live and one must go, the old callback's late result says what happened, and the seat's next
     *  script still loads what the reclaimed one stored. */
    @Test
    fun `a live seat whose paused program was reclaimed is told why, and keeps its values`() = runTest {
        runtime = ValueKeepingRuntime(capacity = 1)
        val manager = pool()
        try {
            liveness += listOf("seat" to true, "other" to true)
            atPrompt += "seat"
            val callback = start(manager, "seat", "seat/main", source = STORE_SOURCE)
            clock.now += 1.minutes.inWholeMilliseconds
            start(manager, "other", "other/main")
            assertEquals(emptyList<String>(), refusals)
            val late = resolve(manager, "seat", "seat/main", callback)
            assertTrue("live session closed under pool pressure" in late, late)
            assertTrue("1/1 live cells" in late, "the seat reads how full the pool was: $late")
            assertTrue("values the session stored are kept" in late && "source was not rerun" in late, late)
            assertTrue(FINISHED !in late, "a reclaimed program never reports its own result: $late")
            clock.now += 1.minutes.inWholeMilliseconds
            val loaded = runScript(manager, "seat", "seat/main", "load", LOAD_SOURCE)
            assertTrue("loaded 7" in loaded, "the seat's next script lost what it stored: $loaded")
            assertEquals(3, runtime.starts, "the reclaimed program is never rerun")
        } finally {
            manager.onHeadStop()
        }
    }

    private suspend fun soak(minutes: Int) {
        val manager = pool()
        try {
            for (minute in 0 until minutes) {
                clock.now = START_MS + minute.minutes.inWholeMilliseconds
                soakMinute = minute
                endsAt.filterValues { it == minute }.keys.forEach { liveness[it] = false }
                for (seat in 0 until SEATS) seatMinute(manager, "seat-$seat", seat, minute)
                transientMinute(manager, minute)
            }
        } finally {
            manager.onHeadStop()
        }
        assertEquals(emptyList<String>(), refusals, "scripts refused while parked cells held the pool")
        assertTrue(finished > 0, "no returning seat read its own script's result ($toldReclaimed told of a reclaim)")
        assertTrue(logLines.none { "pool refusal" in it }, logLines.filter { "pool refusal" in it }.toString())
        assertTrue(runtime.starts > POOL_CELLS * 4, "the soak ran past the pool many times: ${runtime.starts}")
        val lostSeatValues = seatKeys.values.toSet().filter { it !in runtime.values }
        assertEquals(emptyList<String>(), lostSeatValues, "a live seat lost its native session values")
        assertTrue(endedKeys.any { it in runtime.closedSessions }, "an ended session's values are freed")
    }

    private fun pool() = CodexCodeModeBridge(
        CodeModeBridgeConfig(
            { runtime },
            stateLocation(),
            retention = CodeModeRetention(),
            clock = clock,
            log = LogSink { logLines += it },
            cellLease = CodeModeCellLease(
                sessionAlive = CodeModeSessionAlive { liveness[it] },
                sessionIdle = CodeModeSessionIdle { it in atPrompt },
                clock = ElapsedClock(clock::millis),
            ),
        ),
    )

    /** A seat lives all day, sits at its prompt a quarter of the time, runs a script every [SEAT_SCRIPT_EVERY]
     *  minutes and returns its result two minutes later, and starts a subagent every [SUBAGENT_EVERY] minutes whose
     *  script parks and is never resumed. */
    private suspend fun seatMinute(manager: CodexCodeModeBridge, session: String, seat: Int, minute: Int) {
        liveness[session] = true
        if ((minute / 30 + seat) % 4 == 0) atPrompt += session else atPrompt -= session
        when ((minute + seat) % SEAT_SCRIPT_EVERY) {
            0 -> {
                val conversation = "$session/main-$minute"
                pendingSeatResults[session] = conversation to start(manager, session, conversation)
                seatKeys[conversation] = runtime.lastSessionKey
            }
            2 -> pendingSeatResults.remove(session)?.let { (conversation, callback) ->
                resolve(manager, session, conversation, callback)
            }
        }
        if ((minute + seat * 3) % SUBAGENT_EVERY == 0) {
            start(manager, session, "$session/agent-$minute", agent = "agent-$minute")
        }
    }

    /** A session that registers, parks a script and ends four minutes later; a headless client that never registers. */
    private suspend fun transientMinute(manager: CodexCodeModeBridge, minute: Int) {
        if (minute % ENDED_SESSION_EVERY == 0) {
            val session = "ended-$minute"
            liveness[session] = true
            start(manager, session, session)
            endsAt[session] = minute + 4
            endedKeys += runtime.lastSessionKey
        }
        if (minute % HEADLESS_EVERY == 0) start(manager, "headless-$minute", "headless-$minute")
    }

    /** Starts a script in [conversation]; it parks waiting for one Read result. Returns that call's id. */
    private suspend fun start(
        manager: CodexCodeModeBridge,
        session: String,
        conversation: String,
        agent: String? = null,
        source: String = "source",
    ): String {
        val outer = "outer-${calls++}"
        val sink = RecordingSink()
        var posts = 0
        val turn = turn(sessionId = session).copy(conversationKey = AgentConversationKey.of(conversation, agent))
        val outcome = manager.interceptor(turn, null, false)
            .intercept(BASE_REQUEST, sink) {
                RoundResult.Outcome(if (posts++ == 0) exec(outer, source) else completedOutcome())
            }.turn()
        val started = outcome is TurnOutcome.Success && outcome.hasToolUse
        if (!started) {
            refusals += "minute $soakMinute, $conversation: $outcome (${runtime.open} cells open)"
            return ""
        }
        return sink.tools.single().id
    }

    /** Returns the request the seat's script result reached the model in. */
    private suspend fun resolve(
        manager: CodexCodeModeBridge,
        session: String,
        conversation: String,
        callback: String,
    ): String {
        if (callback.isEmpty()) return ""
        var posted = ""
        val outcome = manager.interceptor(
            turn(callback, "A", sessionId = session).copy(conversationKey = conversation),
            null,
            false,
        ).intercept(requestWithResult(callback, "A"), RecordingSink()) { body ->
            posted = body
            RoundResult.Outcome(completedOutcome())
        }.turn()
        assertTrue(outcome is TurnOutcome.Success && !outcome.hasToolUse, "a seat's result was not taken: $outcome")
        when {
            FINISHED in posted -> finished++
            "closed under pool pressure" in posted && "source was not rerun" in posted -> toldReclaimed++
            else -> error("a returning seat read neither its result nor why it was reclaimed: $posted")
        }
        return posted
    }

    /** Runs [source] to completion in [conversation] and returns what the model read as its output. */
    private suspend fun runScript(
        manager: CodexCodeModeBridge,
        session: String,
        conversation: String,
        id: String,
        source: String,
    ): String {
        val replies = ArrayDeque(listOf(exec(id, source), completedOutcome()))
        var output = ""
        val posts = mutableListOf<String>()
        val outcome = manager.interceptor(turn(sessionId = session).copy(conversationKey = conversation), null, false)
            .intercept(NEXT_REQUEST, RecordingSink()) { body ->
                posts += body
                Json.parseToJsonElement(body).jsonObject["input"]?.jsonArray.orEmpty()
                    .filterIsInstance<JsonObject>()
                    .firstOrNull { item ->
                        JsonScalars.str(item, "call_id") == id && "output" in JsonScalars.str(item, "type").orEmpty()
                    }
                    ?.let { output = it.toString() }
                RoundResult.Outcome(replies.removeFirst())
            }.turn()
        return output.ifEmpty { "no output for $id; outcome $outcome; posts $posts" }
    }

    private fun exec(id: String, source: String) =
        TurnOutcome.Success(false, false, Usage(), handoffs = RoundHandoffs(customCalls = listOf(outer(id, source))))
}

private val START_MS = 10.hours.inWholeMilliseconds
private const val SCALED_MINUTES = 2 * 60
private const val FULL_MINUTES = 6 * 60
private const val POOL_CELLS = 16
private const val SEATS = 10
private const val SEAT_SCRIPT_EVERY = 12
private const val SUBAGENT_EVERY = 20
private const val ENDED_SESSION_EVERY = 7
private const val HEADLESS_EVERY = 11
private const val FINISHED = "script finished"

// The seat's next user message: a new turn, not a replay of the one its reclaimed script began in.
private const val NEXT_REQUEST =
    """{"input":[{"role":"developer","content":"s"},{"role":"user","content":"next"}]}"""
private const val STORE_SOURCE = "store('v', 7); await tools.Read({})"
private const val LOAD_SOURCE = "text(load('v'))"

/** A native host whose sessions keep values until closed; at most [capacity] cells are open at once. It runs the two
 *  value scripts above; every other script asks for one Read and then finishes. */
private class ValueKeepingRuntime(private val capacity: Int) : NativeCodeModeLifecycle {
    val cells = mutableListOf<ValueCell>()
    val values = mutableMapOf<String, MutableMap<String, String>>()
    val closedSessions = mutableListOf<String>()
    var starts = 0
    var lastSessionKey = ""
    val open: Int get() = cells.count { !it.closed }

    override suspend fun start(source: String, tools: Set<String>, descriptions: Map<String, String>): CodeModeCell =
        error("Native lifecycle must be used")

    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell {
        if (open >= capacity) {
            throw CodeModeCapacityException("Native code-mode capacity reached: $open/$capacity live cells")
        }
        starts++
        lastSessionKey = sessionKey
        val stored = values.getOrPut(sessionKey) { mutableMapOf() }
        if (source == STORE_SOURCE) stored["v"] = "7"
        val loaded = if (source == LOAD_SOURCE) "loaded ${stored["v"] ?: "nothing"}" else null
        return ValueCell("cell-$starts", loaded).also(cells::add)
    }

    override fun closeSession(sessionKey: String) {
        values.remove(sessionKey)
        closedSessions += sessionKey
    }

    override fun close() = Unit
}

private class ValueCell(override val cellId: String, private val loaded: String?) : NativeCodeModeCell {
    var closed = false
    private var steps = 0

    override suspend fun submitResults(results: List<CodeModeResult>) = check(!closed)

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = observe(0)

    override suspend fun observe(yieldTimeMs: Long): CodeModeStep {
        check(!closed)
        return when {
            loaded != null -> CodeModeStep.Completed(loaded).also { closed = true }
            steps++ == 0 -> CodeModeStep.Calls(listOf(CodeModeCall("read-0", "Read", buildJsonObject {})))
            else -> CodeModeStep.Completed(FINISHED).also { closed = true }
        }
    }

    override suspend fun terminate(): CodeModeStep {
        closed = true
        return CodeModeStep.Completed("", terminated = true)
    }

    override fun close() {
        closed = true
    }
}
