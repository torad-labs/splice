package splice.codemode.bridge.state.repository

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class CodeModeSqliteFailureTest : CodeModeSqliteTestSupport() {
    @Test
    fun `disk full is classified and leaves committed state intact`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val baseline = richSnapshot("conv-full", updatedAt = 3_000L)
        repository(loc).use { repo ->
            repo.save("conv-full", 0L, listOf(baseline), emptyList())
            val pages = repo.pageCount()
            repo.setPageLimit(pages + 1)
            val huge = baseline.copy(
                id = "conv-full-huge",
                output = "x".repeat(4 * 1024 * 1024),
                updatedAt = 4_000L,
            )
            val failure = assertThrows(CodeModeSqliteException::class.java) {
                repo.save("conv-full", 1L, listOf(huge), emptyList())
            }
            assertEquals(SqliteFailureKind.DISK_FULL, failure.kind)
            assertEquals(13, failure.sqliteCode)
            assertEquals(listOf(baseline), repo.load().records)
            assertEquals(1L, repo.rows().executionRecords)
        }
    }

    @Test
    fun `busy is classified and bounded while another writer holds the database`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val options = SqliteRepositoryOptions(
            busyTimeoutMs = 50,
            busyAttempts = 2,
            busyRetryDelayMs = 10L,
            clock = fixedClock,
        )
        repository(loc, options).use { repo ->
            rawConnection(loc.dir.resolve("code-mode.db")).use { raw ->
                raw.createStatement().use { statement -> statement.execute("BEGIN IMMEDIATE") }
                val started = System.nanoTime()
                val failure = assertThrows(CodeModeSqliteException::class.java) {
                    repo.save("busy", 0L, listOf(richSnapshot("busy")), emptyList())
                }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertEquals(SqliteFailureKind.BUSY, failure.kind)
                assertTrue(elapsedMs < 2_000L, "busy wait must stay bounded, took ${elapsedMs}ms")
                raw.createStatement().use { it.execute("ROLLBACK") }
            }
            assertEquals(
                CodeModeRepositoryWrite.Committed(1L),
                repo.save("busy", 0L, listOf(richSnapshot("busy")), emptyList()),
            )
        }
    }

    @Test
    fun `corruption is classified on open`(@TempDir tmp: Path) {
        val garbageDir = tmp.resolve("garbage/code-mode")
        Files.createDirectories(garbageDir)
        Files.writeString(garbageDir.resolve("code-mode.db"), "not a sqlite database")
        val failure = assertThrows(CodeModeSqliteException::class.java) {
            repository(location(garbageDir, tmp.resolve("garbage/legacy.json"))).close()
        }
        assertEquals(SqliteFailureKind.CORRUPT, failure.kind)
    }

    @Test
    fun `integrity check reports ok and an unsupported schema version is refused`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        repository(loc).use { repo ->
            repo.save("conv-i", 0L, listOf(richSnapshot("conv-i")), emptyList())
            val integrity = repo.integrityCheck()
            assertTrue(integrity.ok, integrity.detail)
        }
        rawConnection(loc.dir.resolve("code-mode.db")).use { raw ->
            raw.createStatement().use { it.executeUpdate("UPDATE meta SET value = '99' WHERE name = 'schema_version'") }
        }
        val failure = assertThrows(CodeModeSqliteException::class.java) {
            repository(loc).close()
        }
        assertEquals(SqliteFailureKind.INVALID, failure.kind)
        assertTrue("schema version 99" in failure.message.orEmpty())
    }

    @Test
    fun `persistence mapping preserves the existing storage fault categories`() {
        val disk = CodeModeSqliteException(SqliteFailureKind.DISK_FULL, 13, "disk full")
        assertTrue("state is full" in disk.asPersistence().message)
        val corrupt = CodeModeSqliteException(SqliteFailureKind.CORRUPT, 11, "corrupt")
        assertTrue("decoded" in corrupt.asPersistence().message)
        val access = CodeModeSqliteException(SqliteFailureKind.ACCESS, 3, "access")
        assertTrue("owner-only" in access.asPersistence().message)
        val busy = CodeModeSqliteException(SqliteFailureKind.BUSY, 5, "busy")
        assertTrue("storage I/O failed" in busy.asPersistence().message)
        val invalid = CodeModeSqliteException(SqliteFailureKind.INVALID, 19, "invalid")
        assertTrue("invalid" in invalid.asPersistence().message)
    }
}
