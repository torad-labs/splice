package splice.provider.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.TurnOutcome
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.provider.codex.state.lease.CodeModeCellLease
import splice.provider.codex.state.lease.CodeModeSessionAlive
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.failure.CodeModeCapacityException
import kotlin.time.Duration.Companion.minutes

/**
 * Worker slots are the scarce resource. On 2026-09-07 four parked cells (clients that never
 * returned results) held all four slots for an hour, and every new script on every session failed
 * with "runtime failed to start" — a 502 the client retried identically. These pin: a parked cell
 * is reaped after the idle timeout, only dead or aged-unknown cells are reclaimed under pressure,
 * and a capacity refusal reaches the model in the incoming script's output.
 */
class CodexCodeModeCapacityTest : CodeModeBridgeTestSupport() {
    @Test
    fun `four alive parked cells survive pressure and the incoming exec receives a capacity result`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 4)
        val manager = CodexCodeModeBridge(
            CodeModeBridgeConfig(
                { runtime },
                stateLocation(),
                clock = clock,
                log = LogSink { logLines += it },
                cellLease = CodeModeCellLease(
                    sessionAlive = CodeModeSessionAlive { true },
                    clock = ElapsedClock(clock::millis),
                ),
            ),
        )
        try {
            val sinks = parkDetachedCohort(manager, clock)
            assertEquals(4, runtime.open)
            assertTrue(runtime.cells.none { it.closed }, "detached side histories do not evict without pressure")
            assertTrue(stateFiles.records().all { it.getValue("phase").jsonPrimitive.content == "ACTIVE" })
            var posts = 0
            var posted = ""
            val outcome = manager.interceptor(turn(sessionId = "fifth"), null, false)
                .intercept(BASE_REQUEST, RecordingSink()) { body ->
                    posted = body
                    RoundResult.Outcome(if (posts++ == 0) outerOutcome("outer-fifth") else completedOutcome())
                }.turn()
            val capacityReturnedAsToolOutput = outcome is TurnOutcome.Success && !outcome.hasToolUse
            assertTrue(capacityReturnedAsToolOutput, "capacity result is returned as model-visible tool output")
            assertTrue("code-mode worker capacity reached" in posted, posted)
            assertEquals(List(4) { false }, runtime.cells.map { it.closed })
            assertEquals(4, runtime.open)
            assertEquals(4, runtime.starts)
            val id = sinks[1].tools.single().id
            val late = manager.interceptor(
                turn(id, "A", sessionId = "session-1").copy(conversationKey = "original-1"),
                null,
                false,
            ).intercept(requestWithResult(id, "A"), RecordingSink()) {
                RoundResult.Outcome(completedOutcome())
            }.turn()
            assertTrue(late is TurnOutcome.Success && !late.hasToolUse)
            assertEquals(4, runtime.starts, "the pending source resumes without another worker")
        } finally {
            manager.onHeadStop()
        }
    }

    private suspend fun parkDetachedCohort(
        manager: CodexCodeModeBridge,
        clock: MutableClock,
    ): List<RecordingSink> {
        val sinks = List(4) { RecordingSink() }
        for ((index, idleAt) in listOf(2_000L, 1_000L, 3_000L, 4_000L).withIndex()) {
            clock.now = idleAt
            manager.interceptor(
                turn(sessionId = "session-$index").copy(conversationKey = "original-$index"),
                outer("outer-$index"),
                false,
            ).intercept(BASE_REQUEST, sinks[index]) { RoundResult.Outcome(outerOutcome("outer-$index")) }
            val detached = """{"input":[{"role":"user","content":"detached-$index"}]}"""
            manager.interceptor(
                turn(sessionId = "session-$index").copy(conversationKey = "detached-$index"),
                null,
                false,
            ).intercept(detached, RecordingSink()) { RoundResult.Outcome(completedOutcome()) }
        }
        return sinks
    }

    @Test
    fun `capacity retries after each parked reclamation rather than refusing after the first`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 2)
        var denials = 2
        val contended = object : CodeModeRuntime by runtime {
            override suspend fun startSession(
                sessionKey: String,
                source: String,
                tools: Set<String>,
                descriptions: Map<String, String>,
            ): CodeModeCell {
                if (runtime.starts >= 2 && denials-- > 0) throw CodeModeCapacityException("synthetic contention")
                return runtime.start(source, tools, descriptions)
            }
        }
        val manager = bridge(contended, clock = clock)
        try {
            repeat(2) { index ->
                manager.interceptor(turn(sessionId = "parked-$index"), outer("outer-$index"), false)
                    .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-$index")) }
                clock.now += 31.minutes.inWholeMilliseconds
            }
            var posts = 0
            val admitted = manager.interceptor(turn(sessionId = "incoming"), null, false)
                .intercept(BASE_REQUEST, RecordingSink()) {
                    RoundResult.Outcome(if (posts++ == 0) outerOutcome("outer-incoming") else completedOutcome())
                }.turn()
            assertTrue(admitted is TurnOutcome.Success && admitted.hasToolUse)
            assertEquals(listOf(true, true, false), runtime.cells.map { it.closed })
            assertEquals(3, runtime.starts, "capacity refusals never dispatch the incoming source")
        } finally {
            manager.onHeadStop()
        }
    }

    @Test
    fun `capacity reclaims a parked cell only after its session ended`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 1)
        val manager = bridge(runtime, clock = clock)
        manager.interceptor(turn(sessionId = "session-a"), outer("outer-a"), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-a")) }
        val parked = runtime.cells.single()
        clock.now += 3.minutes.inWholeMilliseconds
        deadSessions += "session-a"

        val sink = RecordingSink()
        val outcome = manager.interceptor(turn(sessionId = "session-b"), outer("outer-b"), disableParallel = false)
            .intercept(BASE_REQUEST, sink) { RoundResult.Outcome(outerOutcome("outer-b")) }.turn()

        assertTrue(outcome is TurnOutcome.Success)
        assertTrue((outcome as TurnOutcome.Success).hasToolUse)
        assertTrue(parked.closed)
        assertEquals(2, runtime.starts)
        assertEquals(1, runtime.open)
        assertEquals("LOST", phaseOf("outer-a"))
        assertTrue(logLines.any { "session ended" in it && "outer-a" in it })
    }

    @Test
    fun `a dead session is reaped at capacity without changing its retained history`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 4)
        val manager = bridge(runtime, clock = clock)
        manager.interceptor(turn(sessionId = "session-a"), outer("outer-a"), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-a")) }
        val parked = runtime.cells.single()
        clock.now += 31.minutes.inWholeMilliseconds
        deadSessions += "session-a"

        reapIdleCell(manager)

        assertTrue(parked.closed)
        assertEquals("LOST", phaseOf("outer-a"))
        assertTrue(logLines.any { "session ended" in it })
    }

    @Test
    fun `a lost record retried with the same request continues upstream with its evidence`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 4)
        val manager = bridge(runtime, clock = clock)
        val sink = RecordingSink()
        manager.interceptor(turn(sessionId = "session-a"), outer("outer-a"), disableParallel = false)
            .intercept(BASE_REQUEST, sink) { RoundResult.Outcome(outerOutcome("outer-a")) }
        val readId = sink.tools.single().id
        clock.now += 31.minutes.inWholeMilliseconds
        deadSessions += "session-a"
        reapIdleCell(manager)
        assertEquals("LOST", phaseOf("outer-a"))

        var posted = ""
        val outcome = manager.interceptor(turn(readId, "A"), null, disableParallel = false)
            .intercept(requestWithResult(readId, "A"), RecordingSink()) { body ->
                posted = body
                RoundResult.Outcome(completedOutcome())
            }.turn()

        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertEquals("COMPLETED", phaseOf("outer-a"))
        val items = Json.parseToJsonElement(posted).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
        // The client's callback is folded away; the evidence rides the outer call's own output.
        assertFalse(items.any { it["call_id"]?.jsonPrimitive?.content == readId })
        val output = items.single { it["type"]?.jsonPrimitive?.content == "custom_tool_call_output" }
            .getValue("output").jsonPrimitive.content
        assertTrue("\"status\":\"interrupted\"" in output, output)
        assertTrue(readId in output)
        assertEquals(1, runtime.starts)
    }

    @Test
    fun `interruption evidence past the worker text limit completes with every result`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 4, callsPerCell = 2)
        val manager = bridge(runtime, clock = clock)
        val (posted, ids) = lostThenResolved(manager, clock, BIG_RESULT_CHARS)

        val output = interruptionOutput(posted)
        assertTrue(output.length > WORKER_TEXT_BYTES, "evidence is ${output.length} chars")
        assertTrue(ids.all { it in output })
        assertFalse("[truncated" in output)
        assertEquals("COMPLETED", phaseOf("outer-a"))
    }

    @Test
    fun `interruption evidence past the upstream budget is truncated per result`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 4, callsPerCell = 2)
        val manager = CodexCodeModeBridge(
            CodeModeBridgeConfig(
                { runtime },
                stateLocation(),
                clock = clock,
                bounds = CodeModeScriptBounds(maxOutputChars = SMALL_BUDGET_CHARS),
                log = LogSink { logLines += it },
                cellLease = CodeModeCellLease(
                    sessionAlive = CodeModeSessionAlive { id -> if (id in deadSessions) false else null },
                ),
            ),
        )
        // Each result fits the budget on its own; together they do not.
        val (posted, ids) = lostThenResolved(manager, clock, SMALL_BUDGET_CHARS * 2 / 3)

        val output = interruptionOutput(posted)
        assertTrue(output.length <= SMALL_BUDGET_CHARS, "evidence is ${output.length} chars")
        assertTrue(ids.all { it in output })
        assertEquals(2, Regex("\\[truncated \\d+ chars]").findAll(output).count())
        assertEquals("COMPLETED", phaseOf("outer-a"))
    }

    /** Starts a two-call script, lets the idle reap lose it, then returns the results: the body
     *  posted upstream and the two callback ids. */
    private suspend fun lostThenResolved(
        manager: CodexCodeModeBridge,
        clock: MutableClock,
        resultChars: Int,
    ): Pair<String, List<String>> {
        val sink = RecordingSink()
        manager.interceptor(turn(sessionId = "session-a"), outer("outer-a"), disableParallel = false)
            .intercept(BASE_REQUEST, sink) { RoundResult.Outcome(outerOutcome("outer-a")) }
        val ids = sink.tools.map { it.id }
        clock.now += 31.minutes.inWholeMilliseconds
        deadSessions += "session-a"
        reapIdleCell(manager)
        assertEquals("LOST", phaseOf("outer-a"))

        val results = ids.mapIndexed { index, id -> CodeModeResult(id, "xy"[index].toString().repeat(resultChars)) }
        var posted = ""
        val outcome = manager.interceptor(turn(results = results), null, disableParallel = false)
            .intercept(requestWithResults(results), RecordingSink()) { body ->
                posted = body
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        return posted to ids
    }

    private fun requestWithResults(results: List<CodeModeResult>): String = results.joinToString(
        prefix = """{"input":[{"role":"developer","content":"s"},""",
        postfix = "]}",
    ) { result ->
        """{"type":"function_call","call_id":"${result.id}","name":"Read","arguments":"{}"},""" +
            """{"type":"function_call_output","call_id":"${result.id}","output":"${result.output}"}"""
    }

    private fun interruptionOutput(posted: String): String =
        Json.parseToJsonElement(posted).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "custom_tool_call_output" }
            .getValue("output").jsonPrimitive.content
            .also { assertTrue("\"status\":\"interrupted\"" in it, it) }

    private fun phaseOf(outerCallId: String): String =
        stateFiles.records()
            .single { it.getValue("outerCallId").jsonPrimitive.content == outerCallId }
            .getValue("phase").jsonPrimitive.content
}

/** Each started cell emits [callsPerCell] Read calls and then parks until closed; at most [capacity] are open. */
private class BoundedRuntime(private val capacity: Int, private val callsPerCell: Int = 1) : CodeModeRuntime {
    val cells = mutableListOf<ParkedCell>()
    var starts = 0
    val open: Int get() = cells.count { !it.closed }

    override suspend fun start(
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
    ): CodeModeCell {
        if (open >= capacity) {
            throw CodeModeCapacityException("synthetic pool full: every retained engine has a live cell")
        }
        starts++
        return ParkedCell(callsPerCell).also(cells::add)
    }

    override fun close() = Unit
}

private class ParkedCell(private val calls: Int) : CodeModeCell {
    var closed = false
    private var advances = 0

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep =
        if (advances++ == 0) {
            CodeModeStep.Calls(List(calls) { CodeModeCall("read-$it", "Read", buildJsonObject {}) })
        } else {
            CodeModeStep.Completed("done")
        }

    override fun close() {
        closed = true
    }
}

/** Unknown liveness cannot keep parked worker slots forever, but an advancing cell is never idle. */
class CodeModeUnknownCapacityTest : CodeModeBridgeTestSupport() {
    @Test
    fun `full pool reclaims the globally oldest unknown parked cell at the idle bound`() = runTest {
        val clock = MutableClock(2_000)
        val runtime = BoundedRuntime(capacity = 2)
        val manager = bridge(runtime, clock = clock)
        manager.interceptor(turn(sessionId = "newer"), outer("outer-newer"), false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-newer")) }
        clock.now = 1_000
        val olderSink = RecordingSink()
        manager.interceptor(turn(sessionId = "older"), outer("outer-older"), false)
            .intercept(BASE_REQUEST, olderSink) { RoundResult.Outcome(outerOutcome("outer-older")) }
        clock.now = 1_000 + 30.minutes.inWholeMilliseconds
        try {
            val sink = RecordingSink()
            val outcome = incoming(manager, sink)
            assertTrue(outcome is TurnOutcome.Success && outcome.hasToolUse, "pool-full refusal: $outcome; $logLines")
            assertFalse(runtime.cells[0].closed, "record insertion order is not least-recently-used order")
            assertTrue(runtime.cells[1].closed)
            assertEquals(3, runtime.starts)
            val lost = stateFiles.records().single { it["outerCallId"]?.jsonPrimitive?.content == "outer-older" }
            assertEquals("LOST", lost.getValue("phase").jsonPrimitive.content)
            assertEquals(1, lost.getValue("pending").jsonArray.size, "callback evidence survives the eviction")
            assertTrue("source was not rerun" in lost.getValue("error").jsonPrimitive.content)
            assertEquals(1_000L, lost.getValue("updatedAt").jsonPrimitive.content.toLong())
            assertEquals(1, lost.getValue("issued").jsonArray.size, "durable issuance survives the eviction")
            val callback = olderSink.tools.single().id
            val resumedSink = RecordingSink()
            val resumed = manager.interceptor(turn(callback, "A", sessionId = "older"), null, false)
                .intercept(requestWithResult(callback, "A"), resumedSink) {
                    RoundResult.Outcome(completedOutcome())
                }.turn()
            assertTrue(resumed is TurnOutcome.Success && !resumed.hasToolUse)
            assertTrue(resumedSink.tools.isEmpty())
            assertEquals(3, runtime.starts, "the reclaimed source is never restarted")
        } finally {
            manager.onHeadStop()
        }
    }

    @Test
    fun `a full native pool reclaims the oldest unknown session cell idle past the bound`() = runTest {
        // Dec 16: native cells were exempt from every reclaim while their session read unknown, so 52 of them held the
        // whole budget and every new script failed to start. A fresh unknown cell still survives (the test below).
        val clock = MutableClock(2_000)
        val runtime = BoundedNativeRuntime(capacity = 2)
        val manager = bridge(runtime, clock = clock)
        try {
            manager.interceptor(turn(sessionId = "newer"), outer("outer-newer"), false)
                .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-newer")) }
            clock.now = 1_000
            manager.interceptor(turn(sessionId = "older"), outer("outer-older"), false)
                .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-older")) }
            clock.now = 1_000 + 30.minutes.inWholeMilliseconds
            val outcome = incoming(manager)
            assertTrue(outcome is TurnOutcome.Success && outcome.hasToolUse, "pool-full refusal: $outcome; $logLines")
            assertFalse(runtime.cells[0].closed, "the newer idle cell keeps its session")
            assertTrue(runtime.cells[1].closed, "the oldest unknown cell yields to the incoming script")
            assertEquals(3, runtime.starts)
        } finally {
            manager.onHeadStop()
        }
    }

    @Test
    fun `capacity preserves a live cell and a fresh unknown cell while reporting refusal to the model`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 2)
        val manager = CodexCodeModeBridge(
            CodeModeBridgeConfig(
                { runtime },
                stateLocation(),
                clock = clock,
                log = LogSink { logLines += it },
                cellLease = CodeModeCellLease(
                    sessionAlive = CodeModeSessionAlive { if (it == "alive") true else null },
                    clock = ElapsedClock(clock::millis),
                ),
            ),
        )
        try {
            manager.interceptor(turn(sessionId = "alive"), outer("outer-alive"), false)
                .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-alive")) }
            clock.now += 29.minutes.inWholeMilliseconds
            manager.interceptor(turn(sessionId = "unknown"), outer("outer-unknown"), false)
                .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-unknown")) }
            val admitted = incoming(manager, RecordingSink())
            assertTrue(admitted is TurnOutcome.Success && !admitted.hasToolUse)
            assertFalse(runtime.cells[0].closed)
            assertFalse(runtime.cells[1].closed)
            assertEquals(2, runtime.starts)
            assertTrue(logLines.any { "alive=1" in it && "unknown=1" in it }, logLines.toString())
        } finally {
            manager.onHeadStop()
        }
    }

    @Test
    fun `an unknown session executing past the idle bound cannot be evicted`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = BoundedRuntime(capacity = 1)
        val advancing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gated = object : CodeModeRuntime by runtime {
            override suspend fun startSession(
                sessionKey: String,
                source: String,
                tools: Set<String>,
                descriptions: Map<String, String>,
            ): CodeModeCell {
                val cell = runtime.start(source, tools, descriptions)
                return object : CodeModeCell by cell {
                    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
                        if (results.isNotEmpty()) {
                            advancing.complete(Unit)
                            release.await()
                        }
                        return cell.advance(results)
                    }
                }
            }
        }
        val manager = bridge(gated, clock = clock)
        val sink = RecordingSink()
        manager.interceptor(turn(), outer("outer-running"), false)
            .intercept(BASE_REQUEST, sink) { RoundResult.Outcome(outerOutcome("outer-running")) }
        val id = sink.tools.single().id
        val request = async {
            manager.interceptor(turn(id, "A"), null, false)
                .intercept(requestWithResult(id, "A"), RecordingSink()) { RoundResult.Outcome(completedOutcome()) }
        }
        advancing.await()
        clock.now += 31.minutes.inWholeMilliseconds
        try {
            val refusal = incoming(manager)
            assertTrue(refusal is TurnOutcome.Success && !refusal.hasToolUse)
            assertFalse(runtime.cells.single().closed)
            assertTrue(logLines.any { "executing=1" in it }, logLines.toString())
        } finally {
            release.complete(Unit)
            request.await()
            manager.onHeadStop()
        }
    }

    private suspend fun incoming(manager: CodexCodeModeBridge, sink: RecordingSink = RecordingSink()): TurnOutcome {
        var posts = 0
        return manager.interceptor(turn(sessionId = "incoming"), null, false)
            .intercept(BASE_REQUEST, sink) {
                RoundResult.Outcome(if (posts++ == 0) outerOutcome("outer-incoming") else completedOutcome())
            }.turn()
    }
}

private const val BIG_RESULT_CHARS = 40_000
private const val WORKER_TEXT_BYTES = 65_536
private const val SMALL_BUDGET_CHARS = 8_192

/** [BoundedRuntime] on the native lifecycle: each session's cell emits one Read call and parks holding its values. */
private class BoundedNativeRuntime(private val capacity: Int) : NativeCodeModeLifecycle {
    val cells = mutableListOf<NativeParkedCell>()
    var starts = 0

    override suspend fun start(source: String, tools: Set<String>, descriptions: Map<String, String>): CodeModeCell =
        error("Native lifecycle must be used")

    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell {
        if (cells.count { !it.closed } >= capacity) {
            throw CodeModeCapacityException("synthetic native pool full: every cell holds a session")
        }
        starts++
        return NativeParkedCell("cell-$starts").also(cells::add)
    }

    override fun closeSession(sessionKey: String) = Unit

    override fun close() = Unit
}

private class NativeParkedCell(override val cellId: String) : NativeCodeModeCell {
    var closed = false
    private var steps = 0

    override suspend fun submitResults(results: List<CodeModeResult>) = check(!closed)

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = observe(0)

    override suspend fun observe(yieldTimeMs: Long): CodeModeStep {
        check(!closed)
        return if (steps++ == 0) {
            CodeModeStep.Calls(listOf(CodeModeCall("read-0", "Read", buildJsonObject {})))
        } else {
            CodeModeStep.Completed("done")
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
