// NEW: the provider addresses and expires runtime engines with its existing conversation key.
package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeStep
import splice.upstream.failure.CodeModeCapacityException
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration.Companion.hours

class CodeModeSessionOwnershipTest : CodeModeBridgeTestSupport() {
    @Test
    fun `provider starts use the persisted session conversation and model identity`() = runTest {
        val runtime = AddressedRuntime()
        val manager = bridge(runtime)
        val turns = listOf(
            turn(sessionId = "fixture-a"),
            turn(sessionId = "fixture-b"),
            turn(sessionId = "fixture-a").copy(conversationKey = "fixture-conversation"),
            turn(sessionId = "fixture-a", model = "gpt-6-sol"),
        )
        turns.forEachIndexed { index, turn ->
            manager.interceptor(turn, outer("outer-$index"), disableParallel = false)
                .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-$index")) }
        }
        val expected = turns.map { sha256("${it.sessionId}\u0000${it.conversationKey}\u0000${it.model}") }
        assertEquals(4, expected.toSet().size)
        assertEquals(expected, runtime.starts)
        assertEquals(expected.toSet(), stateFiles.records().map { it.getValue("key").jsonPrimitive.content }.toSet())
        manager.onHeadStop()
    }

    @Test
    fun `expired code mode state closes exactly its session engine`() = runTest {
        val clock = MutableClock(1_000)
        val runtime = AddressedRuntime()
        val manager = bridge(runtime, ttl = 1.hours, clock = clock)
        manager.interceptor(turn(), outer(), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome()) }
        val key = runtime.starts.single()
        clock.now += 2.hours.inWholeMilliseconds
        sweepOwnHistory(manager)
        assertEquals(listOf(key), runtime.ended)
        assertTrue(runtime.cells.single().closed)
        manager.onHeadStop()
    }

    @Test
    fun `positive session death closes its engine without closing a live sibling`() = runTest {
        val runtime = AddressedRuntime()
        val manager = bridge(runtime)
        manager.interceptor(turn(sessionId = "session-a"), outer("outer-a"), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-a")) }
        manager.interceptor(turn(sessionId = "session-b"), outer("outer-b"), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-b")) }
        deadSessions += "session-a"
        reapIdleCell(manager)
        assertEquals(listOf(runtime.starts.first()), runtime.ended)
        assertTrue(runtime.cells.first().closed)
        assertEquals(false, runtime.cells.last().closed)
        manager.onHeadStop()
    }

    @Test
    fun `capacity reaches the model with the configured cap and its operator knob`() = runTest {
        val runtime = object : CodeModeRuntime {
            override suspend fun start(
                source: String,
                tools: Set<String>,
                descriptions: Map<String, String>,
            ): CodeModeCell = throw CodeModeCapacityException("24576 MiB head budget: quirks.code_mode_memory_mb")

            override fun close() = Unit
        }
        val manager = bridge(runtime)
        var posted = ""
        var posts = 0
        val outcome = manager.interceptor(turn(), null, disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { body ->
                posted = body
                RoundResult.Outcome(if (posts++ == 0) outerOutcome() else completedOutcome())
            }.turn()
        assertTrue(outcome is splice.core.turn.TurnOutcome.Success)
        assertTrue("24576 MiB" in posted)
        assertTrue("quirks.code_mode_memory_mb" in posted)
        manager.onHeadStop()
    }

    /** The persisted spelling of a key, computed here without the production digest. */
    private fun sha256(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    private class AddressedRuntime : CodeModeRuntime {
        val starts = mutableListOf<String>()
        val ended = mutableListOf<String>()
        val cells = mutableListOf<ScriptedCell>()

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell = error("Provider starts must carry their existing session identity")

        override suspend fun startSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell {
            starts += sessionKey
            val calls = CodeModeStep.Calls(listOf(CodeModeCall("1", "Read", JsonObject(emptyMap()))))
            return ScriptedCell(ArrayDeque(listOf(calls))).also(cells::add)
        }

        override fun closeSession(sessionKey: String) {
            ended += sessionKey
        }

        override fun close() = Unit
    }
}
