package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class CodeModeSqliteRepositoryTest : CodeModeSqliteTestSupport() {
    @Test
    fun `execution snapshots and expiry markers round trip with pending callbacks and unknown dispatch`(
        @TempDir tmp: Path,
    ) {
        val loc = location(tmp.resolve("code-mode"))
        val rich = richSnapshot("conv-a")
        val second = richSnapshot("conv-b", updatedAt = 2_000L).copy(id = "conv-b-s2")
        val marker = expired("conv-a", "digest-a", 1_500L)
        repository(loc).use { repo ->
            assertEquals(CodeModeRepositoryWrite.Committed(1L), repo.save("conv-a", 0L, listOf(rich), listOf(marker)))
            assertEquals(CodeModeRepositoryWrite.Committed(1L), repo.save("conv-b", 0L, listOf(second), emptyList()))
            val loaded = repo.load()
            assertEquals(listOf(rich, second), loaded.records)
            assertEquals(listOf(marker), loaded.expired)
            assertEquals(mapOf("conv-a" to 1L, "conv-b" to 1L), loaded.executionRevisions)
            assertTrue(loaded.historyRevisions.isEmpty())

            val updated = rich.copy(output = "updated", updatedAt = 3_000L)
            assertEquals(
                CodeModeRepositoryWrite.Committed(2L),
                repo.save("conv-a", 1L, listOf(updated), listOf(marker)),
            )
            val conflict = repo.save("conv-a", 1L, listOf(updated), emptyList())
            assertEquals(CodeModeRepositoryWrite.RevisionConflict("conv-a", 1L, 2L), conflict)
            assertEquals(listOf(second, updated), repo.load().records)
            val bad = assertThrows(CodeModeSqliteException::class.java) {
                repo.save("conv-a", 2L, listOf(second), emptyList())
            }
            assertEquals(SqliteFailureKind.INVALID, bad.kind)
        }
    }

    @Test
    fun `history deltas preserve exact upstream authority receipts branches and callback media`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val (deltas, expected) = historyChain("history-a")
        repository(loc).use { repo ->
            appendChain(repo, "history-a", deltas, expected)
            assertEquals(expected, repo.readHistory("history-a"))
            assertEquals(mapOf("history-a" to 3L), repo.load().historyRevisions)
        }
        repository(loc).use { reopened ->
            val restored = reopened.readHistory("history-a")
            assertEquals(expected, restored)
            val receipt = restored?.posts?.last()?.callbacks?.get("cb-1")
            assertNotNull(receipt)
            assertEquals(listOf(JsonPrimitive("image-1")), receipt?.media)
            assertFalse(receipt?.isError ?: true)
            assertEquals(3, restored?.posts?.map { it.id }?.toSet()?.size ?: 0)
        }
    }

    @Test
    fun `history replacement round trips and rejects non-contiguous revisions`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val (deltas, expected) = historyChain("history-r")
        repository(loc).use { repo ->
            val replaced = repo.replaceHistory("history-r", deltas.map { it.delta }, expected)
            assertEquals(CodeModeRepositoryWrite.Committed(expected.revision), replaced)
            assertEquals(expected, repo.readHistory("history-r"))
            val broken = deltas.map { it.delta }.filter { it.revision > 1L }
            val error = assertThrows(CodeModeSqliteException::class.java) {
                repo.replaceHistory("history-r", broken, expected)
            }
            assertEquals(SqliteFailureKind.INVALID, error.kind)
        }
    }

    @Test
    fun `stale revisions and ownership generations are refused without changing durable state`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val recordA = richSnapshot("a", updatedAt = 2_000L)
        val recordB = richSnapshot("b", updatedAt = 2_000L)
        val repo1 = repository(loc)
        assertEquals(1L, repo1.ownerGeneration)
        assertEquals(CodeModeRepositoryWrite.Committed(1L), repo1.save("a", 0L, listOf(recordA), emptyList()))
        assertEquals(CodeModeRepositoryWrite.Committed(1L), repo1.save("b", 0L, listOf(recordB), emptyList()))
        assertEquals(setOf("a"), repo1.retire(setOf("a")))

        repository(loc).use { repo2 ->
            assertEquals(2L, repo2.ownerGeneration)
            assertEquals(
                CodeModeRepositoryWrite.NotOwner("a", 2L),
                repo2.save("a", 1L, listOf(recordA.copy(output = "stolen")), emptyList()),
            )
            assertNull(repo2.adopt("a"))
            assertEquals(
                CodeModeRepositoryWrite.Committed(2L),
                repo2.save("b", 1L, listOf(recordB.copy(output = "new")), emptyList()),
            )
            assertEquals(
                CodeModeRepositoryWrite.NotOwner("b", 1L),
                repo1.save("b", 1L, listOf(recordB.copy(output = "old")), emptyList()),
            )
            assertEquals(
                CodeModeRepositoryWrite.Committed(2L),
                repo1.save("a", 1L, listOf(recordA.copy(output = "kept")), emptyList()),
            )
            repo1.releaseHold("a")
            assertEquals(2L, repo2.adopt("a"))
            assertEquals(
                CodeModeRepositoryWrite.Committed(3L),
                repo2.save("a", 2L, listOf(recordA.copy(output = "adopted")), emptyList()),
            )
            assertEquals(
                CodeModeRepositoryWrite.NotOwner("a", 1L),
                repo1.save("a", 2L, listOf(recordA.copy(output = "stale")), emptyList()),
            )
        }
        repo1.close()
    }

    @Test
    fun `online backup captures committed WAL rows and restores owner-only`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val (deltas, historyState) = historyChain("history-b")
        val record = richSnapshot("conv-b", updatedAt = 5_000L)
        val marker = expired("conv-b", "digest-b", 5_000L)
        val backupDir = tmp.resolve("backups")
        val target = backupDir.resolve("head.db")
        repository(loc).use { repo ->
            repo.save("conv-b", 0L, listOf(record), listOf(marker))
            appendChain(repo, "history-b", deltas, historyState)
            assertTrue(Files.exists(loc.dir.resolve("code-mode.db-wal")))
            repo.backup(target)
            assertOwnerOnlyDirectory(backupDir)
            assertOwnerOnly(target)
            val restoredDir = tmp.resolve("restored/code-mode")
            Files.createDirectories(restoredDir)
            Files.copy(target, restoredDir.resolve("code-mode.db"))
            val restoredLoc = location(restoredDir, tmp.resolve("restored/legacy.json"))
            repository(restoredLoc).use { restored ->
                val snapshot = restored.load()
                assertEquals(listOf(record), snapshot.records)
                assertEquals(listOf(marker), snapshot.expired)
                assertEquals(historyState, restored.readHistory("history-b"))
            }
            assertEquals(listOf(record), repo.load().records)
            assertEquals(historyState, repo.readHistory("history-b"))
        }
        val invalid = assertThrows(CodeModeSqliteException::class.java) {
            repository(loc).use { repo -> repo.backup(loc.dir.resolve("code-mode.db")) }
        }
        assertEquals(SqliteFailureKind.INVALID, invalid.kind)
    }

    @Test
    fun `history row corruption is classified and state clear trims execution and history together`(
        @TempDir tmp: Path,
    ) {
        val loc = location(tmp.resolve("code-mode"))
        val (deltas, expected) = historyChain("history-c")
        repository(loc).use { repo ->
            repo.save("history-c", 0L, listOf(richSnapshot("history-c")), emptyList())
            appendChain(repo, "history-c", deltas, expected)
            repo.clear()
            assertEquals(CodeModeRepositoryRows(0L, 0L, 0L, 0L, 0L), repo.rows())
            assertNull(repo.readHistory("history-c"))
        }
        repository(loc).use { repo -> repo.save("history-c", 0L, listOf(richSnapshot("history-c")), emptyList()) }
        rawConnection(loc.dir.resolve("code-mode.db")).use { raw ->
            raw.createStatement().use { it.executeUpdate("UPDATE execution_records SET snapshot = '{broken'") }
        }
        repository(loc).use { repo ->
            val failure = assertThrows(CodeModeSqliteException::class.java) { repo.load() }
            assertEquals(SqliteFailureKind.CORRUPT, failure.kind)
        }
    }
}
