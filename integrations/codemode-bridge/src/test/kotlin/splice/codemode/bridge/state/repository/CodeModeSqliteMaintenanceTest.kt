package splice.codemode.bridge.state.repository

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeJournaling
import splice.codemode.bridge.CodeModePersistedState
import splice.codemode.bridge.CodeModeRetention
import splice.codemode.bridge.CodeModeRuntimes
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.state.kept.CodeModeClosedStore
import splice.codemode.bridge.state.kept.CodeModeStoreRemoval
import splice.core.perf.InputDigest
import splice.core.util.WallClock
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeRuntime
import java.nio.file.Files
import java.nio.file.Path

internal class CodeModeSqliteMaintenanceTest : CodeModeSqliteTestSupport() {
    @Test
    fun `sqlite engine includes the WAL reset fix and enforces WAL FULL and file temp store`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        repository(loc).use { repo ->
            val version = repo.engineVersion()
            val parsed = version.split(".").map(String::toInt)
            assertTrue(
                parsed[0] > 3 || (parsed[0] == 3 && (parsed[1] > 51 || (parsed[1] == 51 && parsed[2] >= 3))),
                "SQLite $version must include the 3.51.3 WAL-reset fix",
            )
            val pragmas = repo.pragmas()
            assertEquals("wal", pragmas["journal_mode"])
            assertEquals("2", pragmas["synchronous"])
            assertEquals("1", pragmas["temp_store"])
            assertTrue(repo.save("k", 0L, listOf(richSnapshot("k")), emptyList()) is CodeModeRepositoryWrite.Committed)
            assertOwnerOnlyDirectory(loc.dir)
            assertOwnerOnlyDirectory(loc.dir.resolve("tmp"))
            assertOwnerOnly(loc.dir.resolve("code-mode.db"))
            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                val sidecar = loc.dir.resolve("code-mode.db$suffix")
                if (Files.exists(sidecar)) assertOwnerOnly(sidecar)
            }
        }
    }

    @Test
    fun `execution expiry and history retention are independent and row-aware`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        var now = 1_000L
        val clock = WallClock { now }
        repository(loc, SqliteRepositoryOptions(clock = clock)).use { repo ->
            val oldRecord = richSnapshot("old", updatedAt = 1_000L)
            val oldMarker = expired("old", "old-digest", 1_000L)
            assertEquals(
                CodeModeRepositoryWrite.Committed(1L),
                repo.save("old", 0L, listOf(oldRecord), listOf(oldMarker)),
            )
            var history = CodeModeHistoryState("old", emptyList(), nextId = 1L)
            val first = preparedEntry(
                history,
                splice.codemode.bridge.history.CodeModeLedgerEntry(
                    listOf(historyItem("a")),
                    listOf(historyItem("a")),
                    emptyList(),
                ),
            )
            assertEquals(
                CodeModeRepositoryWrite.Committed(1L),
                repo.appendHistory("old", 0L, first.second, first.first),
            )
            history = first.first
            repo.save("protected", 0L, listOf(richSnapshot("protected", updatedAt = 1_000L)), emptyList())
            repo.save("held", 0L, listOf(richSnapshot("held", updatedAt = 1_000L)), emptyList())

            assertTrue(repo.trimExecutionBefore("old", 2_000L))
            assertFalse(repo.trimExecutionBefore("old", 2_000L))
            assertEquals(history, repo.readHistory("old"))
            assertEquals(CodeModeRepositoryRows(2L, 2L, 0L, 1L, 1L), repo.rows())

            now = 3_000L
            repo.trimBefore(2_000L, protectedKeys = setOf("protected"), heldDigests = setOf(InputDigest.hex("held")))
            assertEquals(CodeModeRepositoryRows(2L, 2L, 0L, 0L, 0L), repo.rows())
            assertNull(repo.readHistory("old"))
            assertEquals(setOf("protected", "held"), repo.load().records.map { it.key }.toSet())

            repo.clear(protectedKeys = setOf("protected"), heldDigests = setOf(InputDigest.hex("held")))
            assertEquals(2L, repo.rows().executionRecords)
            assertEquals(setOf("protected", "held"), repo.load().records.map { it.key }.toSet())
        }
    }

    @Test
    fun `downgrade export and closed store removal cover db sidecars backups and copies`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val record = richSnapshot("conv-d", updatedAt = 4_000L)
        val marker = expired("conv-d", "digest-d", 4_000L)
        val backup = tmp.resolve("code-mode/backups/head.db")
        val downgrade = tmp.resolve("code-mode/downgrade/v1.json")
        repository(loc).use { repo ->
            repo.save("conv-d", 0L, listOf(record), listOf(marker))
            repo.backup(backup)
            repo.exportDowngrade(downgrade)
            assertOwnerOnly(downgrade)
            assertOwnerOnly(backup)
            val decoded = json.decodeFromString(CodeModePersistedState.serializer(), Files.readString(downgrade))
            assertEquals(listOf(record), decoded.records)
            assertEquals(listOf(marker), decoded.expired)
        }
        val legacy = tmp.resolve("legacy.json")
        Files.writeString(legacy, "{}")
        val removal = CodeModeClosedStore(loc.dir, legacy).removeClosedStore(openInProcess = false)
        assertEquals(CodeModeStoreRemoval.Removed(legacyRemoved = true, storeRemoved = true), removal)
        assertFalse(Files.exists(loc.dir))
        assertFalse(Files.exists(legacy))
    }

    @Test
    fun `file and sqlite repositories round trip the same immutable records and history`(@TempDir tmp: Path) {
        val fileLoc = location(tmp.resolve("file/code-mode"), tmp.resolve("file/legacy.json"))
        val sqliteLoc = location(tmp.resolve("sqlite/code-mode"), tmp.resolve("sqlite/legacy.json"))
        val rich = richSnapshot("conv-parity")
        val marker = expired("conv-parity", "digest-p", 2_000L)
        val (deltas, expected) = historyChain("history-p")
        val trial = CodeModeRepositoryTrial(json)
        val fileSnapshot = trial.useFile(fileLoc) { repo ->
            assertEquals(
                CodeModeRepositoryWrite.Committed(1L),
                repo.save("conv-parity", 0L, listOf(rich), listOf(marker)),
            )
            appendChain(repo, "history-p", deltas, expected)
            assertTrue(repo.census().files >= 1L)
            repo.load()
        }
        val sqliteSnapshot = trial.useSqlite(sqliteLoc) { repo ->
            assertEquals(
                CodeModeRepositoryWrite.Committed(1L),
                repo.save("conv-parity", 0L, listOf(rich), listOf(marker)),
            )
            appendChain(repo, "history-p", deltas, expected)
            repo.load()
        }
        assertEquals(fileSnapshot.records, sqliteSnapshot.records)
        assertEquals(fileSnapshot.expired, sqliteSnapshot.expired)
        assertEquals(3L, sqliteSnapshot.historyRevisions["history-p"])
        trial.useFile(fileLoc) { repo -> assertEquals(expected, repo.readHistory("history-p")) }
        trial.useSqlite(sqliteLoc) { repo -> assertEquals(expected, repo.readHistory("history-p")) }
    }

    @Test
    fun `kept store adapter trims and clears non-active rows while sparing active keys`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        var now = 1_000L
        val options = SqliteRepositoryOptions(clock = WallClock { now })
        repository(loc, options).use { repo ->
            repo.save("idle", 0L, listOf(richSnapshot("idle", updatedAt = 1_000L)), emptyList())
            repo.save("active", 0L, listOf(richSnapshot("active", updatedAt = 1_000L)), emptyList())
            val kept = SqliteCodeModeKeptStore(repo, SqliteCodeActiveKeys { setOf("active") })
            assertTrue(kept.census().files >= 1L)
            now = 5_000L
            kept.trimBefore(2_000L)
            assertEquals(listOf("active"), repo.load().records.map { it.key })
            kept.clear()
            assertEquals(listOf("active"), repo.load().records.map { it.key })
        }
    }

    @Test
    fun `sqlite repository is selectable behind the interface while the production bridge stays file`(
        @TempDir tmp: Path,
    ) {
        val trial = CodeModeRepositoryTrial(json)
        val fileLoc = location(tmp.resolve("file-default/code-mode"), tmp.resolve("file-default/legacy.json"))
        val sqliteLoc = location(tmp.resolve("sqlite-select/code-mode"), tmp.resolve("sqlite-select/legacy.json"))
        val file = trial.open(CodeModeRepositoryKind.FILE, fileLoc)
        val sqlite = trial.open(CodeModeRepositoryKind.SQLITE, sqliteLoc)
        try {
            assertTrue(file is FileCodeModeRepository)
            assertTrue(sqlite is SqliteCodeModeRepository)
        } finally {
            file.close()
            sqlite.close()
        }
        val bridgeDir = tmp.resolve("bridge/code-mode")
        val bridgeLegacy = tmp.resolve("bridge/legacy.json")
        val bridge = CodexCodeModeBridge(
            CodeModeBridgeConfig(
                runtimes = unusedRuntime(),
                state = CodeModeStateLocation(bridgeDir, bridgeLegacy, CodeModeJournaling { true }),
                retention = CodeModeRetention(),
            ),
        )
        try {
            assertNotNull(bridge.keptStore().census())
            assertFalse(Files.exists(bridgeDir.resolve("code-mode.db")))
        } finally {
            bridge.onProviderStop()
        }
    }

    @Test
    fun `row census exposes independent execution and history counts`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val (deltas, expected) = historyChain("history-c")
        repository(loc).use { repo ->
            assertEquals(listOf(0L, 0L, 0L, 0L, 0L), rowValues(repo.rows()))
            repo.save("history-c", 0L, listOf(richSnapshot("history-c")), emptyList())
            val first = deltas.first()
            repo.appendHistory(
                "history-c",
                0L,
                first,
                CodeModeHistoryState("history-c", expected.posts, expected.nextId, revision = 1L),
            )
            assertEquals(listOf(1L, 1L, 0L, 1L, 1L), rowValues(repo.rows()))
        }
    }

    private fun unusedRuntime(): CodeModeRuntimes = CodeModeRuntimes {
        object : CodeModeRuntime {
            override suspend fun start(
                source: String,
                tools: Set<String>,
                descriptions: Map<String, String>,
            ): CodeModeCell = error("no script execution expected")

            override fun close() = Unit
        }
    }
}
