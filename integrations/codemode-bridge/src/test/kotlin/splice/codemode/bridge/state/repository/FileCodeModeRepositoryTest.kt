package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.CodeModeDispatch
import splice.codemode.bridge.CodeModeDispatchStage
import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecords
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.durable.CodeModeHistoryDeltas
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import java.nio.file.Path

internal class FileCodeModeRepositoryTest {
    @Test
    fun `storage preserves the dispatch fence until recovery and execution expiry leaves history intact`(
        @TempDir tmp: Path,
    ) {
        val location = CodeModeStateLocation(tmp.resolve("code-mode"), tmp.resolve("legacy.json"))
        val key = "conversation"
        val script = CodeModeRecords.of(key, 1, updatedAt = 1_000L)
        val dispatched = script.snapshot().copy(
            dispatchStarted = true,
            dispatch = CodeModeDispatch(script.id, CodeModeDispatchStage.DISPATCHED),
            revision = 2,
        )
        val marker = CodeModeExpiredSnapshot(key, "previous", setOf("callback"), 1_500L)
        val input = listOf(JsonPrimitive("start"))
        val draft = CodeModeLedgerEntry(input, input, emptyList(), id = 1L)
        val history = CodeModeHistoryState(key, emptyList(), nextId = 2L, revision = 1L)
        val post = CodeModeHistoryDeltas.prepare(history, draft, null)
        val expected = history.copy(posts = listOf(post.entry), memoryBytes = CodeModeHistoryDeltas.weight(post.delta))
        open(location).use { repo ->
            val committed = CodeModeRepositoryWrite.Committed(1L)
            assertEquals(committed, repo.save(key, 0L, listOf(dispatched), listOf(marker)))
            assertEquals(committed, repo.appendHistory(key, 0L, post, expected))
            val stale = repo.save(key, 0L, emptyList(), emptyList())
            assertEquals(CodeModeRepositoryWrite.RevisionConflict(key, 0L, 1L), stale)
            assertTrue(repo.census().files > 0)
        }
        open(location).use { repo ->
            val stored = repo.load()
            assertEquals(listOf(dispatched), stored.records)
            assertEquals(listOf(marker), stored.expired)
            val recovered = stored.records.single().restore().snapshot()
            assertEquals(CodeModeDispatch(script.id, CodeModeDispatchStage.UNKNOWN), recovered.dispatch)
            assertTrue(repo.trimExecutionBefore(key, 2_000L))
            assertTrue(repo.load().records.isEmpty())
            assertEquals(expected, repo.readHistory(key))
        }
    }

    private fun open(location: CodeModeStateLocation): CodeModeDurableRepository =
        FileCodeModeRepository(location, Json { encodeDefaults = true }, {})
}
