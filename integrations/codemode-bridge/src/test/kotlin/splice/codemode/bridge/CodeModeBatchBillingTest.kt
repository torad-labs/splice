package splice.codemode.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Tear
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.turn.noRequestUsage
import splice.core.util.JsonScalars
import splice.upstream.PostingTurnRow
import splice.upstream.RedirectableRoundPost
import splice.upstream.RoundResult
import splice.upstream.RowRelease
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeSource
import splice.upstream.codemode.CodeModeStep
import splice.upstream.failure.CodeModeStartException
import splice.upstream.sse.CustomToolSource
import splice.upstream.sse.WireSink
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class CodeModeBatchBillingTest : CodeModeResponseBatchSupport() {
    @Test
    fun `one failed response has one durable usage owner after both sealed items and restart`() = runTest {
        verify(
            TurnOutcome.Failure(
                cause = FailureCause.Path.Torn(Tear.RESET, toolOpen = false),
                at = Position(Moment.MID_CONTENT, streamBegan = true),
                evidence = FailureEvidence("synthetic source failure"),
                salvagedUsage = usage(),
            ),
        )
    }

    @Test
    fun `one abandoned response has one durable usage owner after both sealed items and restart`() = runTest {
        verify(TurnOutcome.ClientAbandoned(salvagedUsage = usage()))
    }

    @Test
    fun `a different final member recovers the unclaimed response owner bill after failure and restart`() = runTest {
        val host = Host(callback = false, secondCallback = true)
        val manager = bridge(host)
        val terminal = CompletableDeferred<Unit>()
        val ending = TurnOutcome.Failure(
            cause = FailureCause.Path.Torn(Tear.RESET, toolOpen = false),
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence("synthetic"),
            salvagedUsage = usage(),
        )
        val post = BatchPost(host, terminalGate = terminal, ending = ending)
        val sink = RecordingSink()
        manager.interceptor(turn(), disableParallel = false).intercept(BASE_REQUEST, sink, post).turn()
        val id = sink.tools.single().id
        val key = checkNotNull(JsonScalars.str(stateFiles.records().first(), "key"))
        val active = manager.registry.recordsFor(key).single { it.phase == CodeModePhase.ACTIVE }
        val staged = CompletableDeferred<Unit>()
        checkNotNull(manager.driver.streams.find(active)).beforeSettle = Runnable { staged.complete(Unit) }
        terminal.complete(Unit)
        staged.await()
        manager.onHeadStop()
        val restored = bridge(Host(callback = false, restored = true))
        var input = JsonArray(emptyList())
        val result = restored.interceptor(turn(id, "edit-result"), disableParallel = false)
            .intercept(followup(id, "Edit", "edit-result"), RecordingSink()) { body ->
                input = Json.parseToJsonElement(body).jsonObject.getValue("input").jsonArray
                RoundResult.Outcome(TurnOutcome.Success(false, false, noRequestUsage))
            }.turn()
        assertTrue(result is TurnOutcome.Success)
        assertEquals(7L, (result as? TurnOutcome.Success)?.usage?.outputTokens)
        val outputs = canonical(input).drop(2)
        assertTrue(outputs.first().toString().contains("first-output"))
        assertTrue(outputs.last().toString().contains("source was not rerun"))
        assertTrue(restored.registry.recordsFor(key).mapNotNull(restored.registry.source::consume).isEmpty())
        restored.onHeadStop()
    }

    @Test
    fun `terminal source with no posting row checkpoints before hard stop so exact retry bills once`() = runTest {
        val manager = bridge(FailingBootStreamingRuntime())
        val terminalGate = CompletableDeferred<Unit>()
        val billedUsage = Usage(
            inputTokens = 900,
            outputTokens = 11,
            cachedTokens = 400,
            reported = setOf(UsageField.INPUT, UsageField.OUTPUT, UsageField.CACHED),
        )
        val post = StreamingSinglePost(terminalGate, billedUsage)
        val first = manager.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink(), post).turn()
        assertTrue(first is TurnOutcome.Failure, first.toString())
        val key = checkNotNull(JsonScalars.str(stateFiles.records().single(), "key"))
        val record = manager.registry.recordsFor(key).single()
        val round = checkNotNull(manager.driver.streams.find(record))
        terminalGate.complete(Unit)
        withContext(Dispatchers.Default) { withTimeout(5_000) { round.outcome() } }
        val savedSource = stateFiles.records().single()["sourceState"] as JsonObject
        assertEquals(JsonPrimitive(true), savedSource["complete"])
        assertTrue(savedSource["consumed"] == null || savedSource["consumed"] == JsonPrimitive(false))
        assertEquals(11L, JsonScalars.long(savedSource["usage"] as JsonObject, "outputTokens"))

        // Hard stop: construct the next bridge without calling manager.onHeadStop() first.
        val working = ScriptedRuntime(ArrayDeque(listOf(CodeModeStep.Completed("retried-output"))))
        val restored = bridge(working)
        val retried = restored.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) {
                RoundResult.Outcome(TurnOutcome.Success(false, false, noRequestUsage))
            }.turn() as TurnOutcome.Success
        assertEquals(1, working.starts)
        assertEquals(900L, retried.usage.inputTokens)
        assertEquals(11L, retried.usage.outputTokens)
        assertTrue(restored.registry.recordsFor(key).mapNotNull(restored.registry.source::consume).isEmpty())
        restored.onHeadStop()
        manager.onHeadStop()
    }

    @Test
    fun `closing a reclaimed cell frees only its engine while its owed round still bills the posting row`() = runTest {
        val guest = ScriptedCell(
            ArrayDeque(listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))),
        )
        val runtime = StreamingCellRuntime(guest)
        deadSessions += "ended-session"
        val manager = bridge(runtime)
        val terminalGate = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Usage?>()
        val releases = AtomicInteger()
        val billedUsage = Usage(
            inputTokens = 1_200,
            outputTokens = 13,
            cachedTokens = 800,
            reported = setOf(UsageField.INPUT, UsageField.OUTPUT, UsageField.CACHED),
        )
        val post = StreamingSinglePost(
            terminalGate,
            billedUsage,
            postingRow = PostingTurnRow {
                RowRelease { usage ->
                    releases.incrementAndGet()
                    released.complete(usage)
                }
            },
        )
        val sink = RecordingSink()
        val step = manager.interceptor(turn(sessionId = "ended-session"), disableParallel = false)
            .intercept(BASE_REQUEST, sink, post).turn()
        assertTrue(step is TurnOutcome.Success && step.hasToolUse, step.toString())
        reapIdleCell(manager)
        assertTrue(guest.closed, "reclaiming the dead session must close its guest engine")
        assertFalse(released.isCompleted, "reclaiming must not settle the owed row with a cut")
        terminalGate.complete(Unit)
        val usage = checkNotNull(withContext(Dispatchers.Default) { withTimeout(5_000) { released.await() } })
        assertEquals(1, releases.get())
        assertEquals(1_200L, usage.inputTokens)
        assertEquals(13L, usage.outputTokens)
        assertEquals(800L, usage.cachedTokens)
        assertEquals(0L, usage.cutRounds)
        manager.onHeadStop()
        val restored = bridge(Host(callback = false, restored = true))
        val key = checkNotNull(JsonScalars.str(stateFiles.records().single(), "key"))
        assertTrue(restored.registry.recordsFor(key).mapNotNull(restored.registry.source::consume).isEmpty())
        restored.onHeadStop()
    }

    @Test
    fun `two-item successful batch bills its single response owner once across callback turns and restart`() = runTest {
        val host = Host(callback = true, secondCallback = true)
        val manager = bridge(host)
        val batchUsage = Usage(
            inputTokens = 600,
            outputTokens = 9,
            cachedTokens = 200,
            reported = setOf(UsageField.INPUT, UsageField.OUTPUT, UsageField.CACHED),
        )
        val ending = TurnOutcome.Success(
            false,
            false,
            batchUsage,
            handoffs = RoundHandoffs(
                customCalls = listOf(firstCall(), secondCall()),
                nativeOutput = listOf(firstCall().raw, secondCall().raw),
            ),
        )
        val post = BatchPost(host, ending = ending)
        val readSink = RecordingSink()
        val firstTurn = manager.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, readSink, post).turn() as TurnOutcome.Success
        post.secondSealed.await()
        val readId = readSink.tools.single().id
        val editSink = RecordingSink()
        val secondTurn = manager.interceptor(turn(readId, "read-result"), disableParallel = false)
            .intercept(followup(readId), editSink, post).turn() as TurnOutcome.Success
        val editId = editSink.tools.single().id
        val finalTurn = manager.interceptor(turn(editId, "edit-result"), disableParallel = false)
            .intercept(bothResults(readId, editId), RecordingSink(), post).turn() as TurnOutcome.Success
        val totalOutput = firstTurn.usage.outputTokens + secondTurn.usage.outputTokens + finalTurn.usage.outputTokens
        assertEquals(9L, totalOutput, "batch response usage must be billed once across all member turns")
        manager.onHeadStop()
        val saved = stateFiles.records()
        val key = checkNotNull(JsonScalars.str(saved.first(), "key"))
        val restored = bridge(Host(callback = false, restored = true))
        assertTrue(restored.registry.recordsFor(key).mapNotNull(restored.registry.source::consume).isEmpty())
        restored.onHeadStop()
    }

    private inner class StreamingSinglePost(
        private val terminalGate: CompletableDeferred<Unit>,
        private val usage: Usage,
        override val postingRow: PostingTurnRow? = null,
    ) : RedirectableRoundPost {
        override suspend fun invoke(bodyJson: String): RoundResult = error("redirect required")

        override suspend fun into(bodyJson: String, sink: WireSink): RoundResult {
            val call = firstCall()
            sink.customToolSource(CustomToolSource.Started(call.copy(input = "")))
            sink.customToolSource(CustomToolSource.Delta(call.callId, call.input))
            terminalGate.await()
            sink.customToolSource(CustomToolSource.Terminal)
            return RoundResult.Outcome(
                TurnOutcome.Success(false, false, usage, handoffs = RoundHandoffs(customCalls = listOf(call))),
            )
        }
    }

    private class FailingBootStreamingRuntime : CodeModeRuntime {
        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell = throw CodeModeStartException(IOException("synthetic boot failed"))

        override suspend fun startStreamingSession(
            sessionKey: String,
            source: CodeModeSource,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell = throw CodeModeStartException(IOException("synthetic boot failed"))

        override fun close() = Unit
    }

    private class StreamingCellRuntime(private val cell: CodeModeCell) : CodeModeRuntime {
        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell = cell

        override suspend fun startStreamingSession(
            sessionKey: String,
            source: CodeModeSource,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell = cell

        override fun close() = Unit
    }

    private suspend fun verify(ending: TurnOutcome) {
        val host = Host(callback = false)
        val manager = bridge(host)
        val post = BatchPost(host, ending = ending)
        val outcome = manager.interceptor(
            turn(),
            disableParallel = false,
        ).intercept(BASE_REQUEST, RecordingSink(), post).turn()
        assertEquals(ending::class, outcome::class, "the turn must end the way its response did")
        val billed = when (outcome) {
            is TurnOutcome.Failure -> outcome.salvagedUsage.outputTokens
            is TurnOutcome.ClientAbandoned -> outcome.salvagedUsage.outputTokens
            is TurnOutcome.Success -> error("source ending was replaced with success")
        }
        assertEquals(7L, billed)
        manager.onHeadStop()
        val saved = stateFiles.records()
        val receipts = saved.mapNotNull { (it["sourceState"] as? JsonObject)?.get("usage") as? JsonObject }
        assertEquals(listOf(7L), receipts.map { JsonScalars.long(it, "outputTokens") })
        val restored = bridge(Host(callback = false, restored = true))
        val key = checkNotNull(JsonScalars.str(saved.first(), "key"))
        val recovered = restored.registry.recordsFor(key).mapNotNull(restored.registry.source::consume)
        assertTrue(recovered.isEmpty(), "one response bill became independently consumable again after restart")
        restored.onHeadStop()
    }

    private fun usage(): Usage = Usage(outputTokens = 7, reported = setOf(UsageField.OUTPUT))
}
