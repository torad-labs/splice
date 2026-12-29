// NEW: native replay payload grows with history, not with the number of scripts measured on that history.
package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.state.CodeModeNativeChain
import splice.codemode.bridge.stream.CodeModeSourceState
import splice.core.reasoning.ReasoningReplay
import splice.core.util.JsonScalars
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeStep
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class CodeModeNativeStorageTest : CodeModeBridgeTestSupport() {
    private val retained = "x".repeat(256 * 1024)
    private val opening by lazy {
        """{"input":[{"role":"developer","content":"s"},{"role":"user","content":"start"},""" +
            """{"type":"reasoning","id":"native-root","summary":[],"encrypted_content":"$retained"}]}"""
    }

    @Test
    fun `twenty scripts persist a native payload once rather than twenty copies`() = runTest {
        launch(scripts = 20)
        val records = stateFiles.records()
        assertEquals(20, records.size)
        val nativeBytes = records.sumOf { it["nativeSegments"]?.toString()?.toByteArray()?.size ?: 0 }
        assertTrue(nativeBytes < retained.length + 16 * 1024, "native snapshots occupy $nativeBytes bytes")
        val roots = records.flatMap { it["nativeSegments"]?.jsonArray.orEmpty() }
            .flatMap { it.jsonObject.getValue("items").jsonArray }.map { it.jsonObject }
            .filter { JsonScalars.str(it, "id") == "native-root" }
        assertEquals(1, roots.size, "the records keep the client's native item once")
        assertTrue(JsonScalars.str(roots.single(), "encrypted_content") == retained, "its payload is kept whole")
    }

    @Test
    fun `a restored chain sends each script once, after the reasoning the client replays for it`() = runTest {
        launch(scripts = 4)
        // The client replays the history it holds and the reasoning it was shown; since 2026-10-23 that replay is the
        // only copy, and each script that made no client call goes right after its own.
        val restored = manager(QueuedRuntime(ArrayDeque()))
        var posted = ""
        val replay = (1..4).map { n ->
            """{"type":"reasoning","id":"step-$n","summary":[],"encrypted_content":"synthetic-$n"}"""
        }
        val next = replay + """{"role":"user","content":"next"}"""
        val history = opening.removeSuffix("]}") + next.joinToString(",", prefix = ",", postfix = "]}")
        restored.interceptor(turn(), null, disableParallel = false).intercept(history, RecordingSink()) {
            posted = it
            RoundResult.Outcome(completedOutcome())
        }
        val items = (Json.parseToJsonElement(posted).jsonObject.getValue("input") as JsonArray).map { it.jsonObject }
        val shape = items.drop(2).map { it["id"] ?: it["call_id"] ?: it["content"] }.map { it.toString().trim('"') }
        val expected = listOf("native-root") + (1..4).flatMap { listOf("step-$it", "outer-$it", "outer-$it") }
        assertEquals(expected + "next", shape)
        assertTrue(logLines.none { "history rewrite skipped" in it }, logLines.toString())
    }

    @Test
    fun `a parent removed from the checkpoint leaves the client's native as the only copy after restart`() = runTest {
        val runtime = QueuedRuntime(ArrayDeque((1..2).map { ArrayDeque(listOf(CodeModeStep.Completed("done"))) }))
        val manager = manager(runtime)
        var posts = 0
        manager.interceptor(turn(), disableParallel = false).intercept(opening, RecordingSink()) {
            posts++
            RoundResult.Outcome(if (posts <= 2) outerOutcome("outer-$posts") else completedOutcome())
        }
        val store = CodexCodeModeStore(stateLocation(), Json, {})
        val records = store.load().records.map { it.restore() }
        CodeModeNativeChain.link(records)
        val child = records.last()
        val settled = CodeModeSourceState(complete = true, consumed = true)
        child.update { copy(sourceState = settled) }
        store.save(listOf(child), emptyList(), dirtyKeys = setOf(child.key))
        assertEquals(1, stateFiles.records().size)
        assertEquals(settled, store.load().records.single().sourceState, "promotion preserves source settlement")
        val restored = manager(QueuedRuntime(ArrayDeque()))
        // Since 2026-10-23 the client's history is what GPT is sent: splice adds no native copy of its own.
        val history = opening.removeSuffix("]}") + """,{"role":"user","content":"next"}]}"""
        var posted = ""
        restored.interceptor(turn(), disableParallel = false).intercept(history, RecordingSink()) {
            posted = it
            RoundResult.Outcome(completedOutcome())
        }
        val items = Json.parseToJsonElement(posted).jsonObject.getValue("input") as JsonArray
        assertEquals(1, items.count { it.jsonObject["id"]?.toString() == "\"native-root\"" })
    }

    /** One turn on [opening] whose first [scripts] posts each reason and then run a script that finishes. */
    private suspend fun launch(scripts: Int) {
        val steps = (1..scripts).map { ArrayDeque<CodeModeStep>(listOf(CodeModeStep.Completed("done"))) }
        var posts = 0
        manager(QueuedRuntime(ArrayDeque(steps)))
            .interceptor(turn(), null, disableParallel = false).intercept(opening, RecordingSink()) {
                posts++
                RoundResult.Outcome(
                    if (posts <= scripts) {
                        outerOutcome("outer-$posts").run {
                            copy(handoffs = handoffs.copy(reasoningEnvelopes = listOf(reasoning(posts))))
                        }
                    } else {
                        completedOutcome()
                    },
                )
            }
    }

    private fun manager(
        runtime: QueuedRuntime,
        clock: Clock = Clock.fixed(Instant.ofEpochMilli(1_000), ZoneOffset.UTC),
    ) = CodexCodeModeBridge(
        CodeModeBridgeConfig(
            { runtime },
            stateLocation(),
            clock = clock,
            log = { logLines += it },
        ),
    )

    private fun reasoning(n: Int): String = checkNotNull(
        ReasoningReplay.encodeReasoningEnvelope(
            buildJsonObject {
                put("type", "reasoning")
                put("id", "step-$n")
                put("encrypted_content", "synthetic-$n")
            },
        ),
    )
}
