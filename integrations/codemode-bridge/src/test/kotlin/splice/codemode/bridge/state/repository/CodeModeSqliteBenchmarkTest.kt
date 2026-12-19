package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.durable.CodeModeHistoryPrepared
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import java.nio.file.Files
import java.nio.file.Path

internal class CodeModeSqliteBenchmarkTest : CodeModeSqliteTestSupport() {
    @Test
    fun `measure file and sqlite startup commit recovery history backup and storage`(@TempDir tmp: Path) {
        val fileLoc = location(tmp.resolve("file/code-mode"), tmp.resolve("file/legacy.json"))
        val sqliteLoc = location(tmp.resolve("sqlite/code-mode"), tmp.resolve("sqlite/legacy.json"))
        val seed = seedRecords()
        val fileStats = measure(fileLoc, seed, tmp.resolve("file/backup.db"), sqlite = false)
        val sqliteStats = measure(sqliteLoc, seed, tmp.resolve("sqlite/backup.db"), sqlite = true)
        val report = buildJsonObject {
            put("conversations", seed.size)
            put("recordsPerConversation", RECORDS_PER_CONVERSATION)
            put("commitUpdates", COMMIT_UPDATES)
            put("historyPosts", HISTORY_POSTS)
            put("file", fileStats.toJson())
            put("sqlite", sqliteStats.toJson())
        }
        val text = report.toString()
        val reportPath = Path.of("build/reports/codemode-sqlite-benchmark.json")
        Files.createDirectories(reportPath.parent)
        Files.writeString(reportPath, "$text\n")
        println("CODEMODE_SQLITE_BENCHMARK $text")
    }

    private fun seedRecords(): List<String> = (0 until CONVERSATIONS).map { "conv-$it" }

    private fun seedSnapshot(key: String, index: Int): CodeModeRecordSnapshot =
        richSnapshot(key, updatedAt = 1_000L + index).copy(
            id = "$key-record-$index",
            output = "payload-$key-$index-" + "x".repeat(PAYLOAD_CHARS),
            sessionId = "session-$key",
            conversationId = "conversation-$key",
        )

    private fun measure(
        location: CodeModeStateLocation,
        keys: List<String>,
        backupTarget: Path,
        sqlite: Boolean,
    ): Stats {
        val openStarted = System.nanoTime()
        val repo = openRepository(location, sqlite)
        val openMs = elapsedMs(openStarted)
        val startupStarted = System.nanoTime()
        repo.load()
        val loadMs = elapsedMs(startupStarted)
        val revisions = seedAll(repo, keys)
        val commitLatencies = runUpdates(repo, keys, revisions)
        val history = runHistory(repo)
        val walBytes = sidecarBytes(location)
        val (backupMs, backupBytes) = backup(repo, backupTarget)
        val storageBytes = directoryBytes(location.dir)
        repo.close()
        val recoveryStarted = System.nanoTime()
        val recovered = readRecovery(location, sqlite)
        val recoveryMs = elapsedMs(recoveryStarted)
        assertEquals(keys.size * RECORDS_PER_CONVERSATION, recovered, "recovered record count")
        assertEquals(history.expected, reopenHistory(location, sqlite, history.key), "history parity")
        return Stats(
            timings = Timings(openMs, loadMs, recoveryMs),
            latencies = Latencies(commitLatencies, history.latencies),
            backup = Backup(backupMs, backupBytes),
            walBytes = walBytes,
            storageBytes = storageBytes,
            restoredRecords = recovered,
        )
    }

    private fun openRepository(location: CodeModeStateLocation, sqlite: Boolean): CodeModeDurableRepository =
        if (sqlite) {
            SqliteCodeModeRepository(location, json, options = SqliteRepositoryOptions(clock = fixedClock))
        } else {
            FileCodeModeRepository(location, json, splice.core.util.LogSink {})
        }

    private fun seedAll(repo: CodeModeDurableRepository, keys: List<String>): MutableMap<String, Long> =
        keys.associateWith { key ->
            val initial = (0 until RECORDS_PER_CONVERSATION).map { index -> seedSnapshot(key, index) }
            val result = repo.save(key, 0L, initial, emptyList())
            (result as CodeModeRepositoryWrite.Committed).revision
        }.toMutableMap()

    private fun runUpdates(
        repo: CodeModeDurableRepository,
        keys: List<String>,
        revisions: MutableMap<String, Long>,
    ): MutableList<Long> {
        val latencies = mutableListOf<Long>()
        for (step in 0 until COMMIT_UPDATES) {
            val key = keys[step % keys.size]
            val updatedIndex = step % RECORDS_PER_CONVERSATION
            val records = (0 until RECORDS_PER_CONVERSATION).map { index ->
                val base = seedSnapshot(key, index)
                if (index == updatedIndex) base.copy(output = "update-$step") else base
            }
            val started = System.nanoTime()
            val result = repo.save(key, revisions.getValue(key), records, emptyList())
            latencies += System.nanoTime() - started
            revisions[key] = (result as CodeModeRepositoryWrite.Committed).revision
        }
        return latencies
    }

    private fun runHistory(repo: CodeModeDurableRepository): HistoryRun {
        val historyKey = "history-bench"
        var historyState = CodeModeHistoryState(historyKey, emptyList(), nextId = 1L)
        val deltas = mutableListOf<CodeModeHistoryPrepared>()
        repeat(HISTORY_POSTS) { index ->
            val payload = "y".repeat(PAYLOAD_CHARS)
            val draft = CodeModeLedgerEntry(
                covered = listOf(historyItem("covered-$index-$payload")),
                sent = listOf(historyItem("sent-$index-$payload")),
                echoes = emptyList(),
            )
            val prepared = preparedEntry(historyState, draft)
            historyState = prepared.first
            deltas += prepared.second
        }
        val latencies = mutableListOf<Long>()
        var historyRevision = 0L
        for (delta in deltas) {
            val started = System.nanoTime()
            val state = CodeModeHistoryState(
                historyKey,
                historyState.posts,
                historyState.nextId,
                revision = delta.delta.revision,
            )
            val result = repo.appendHistory(historyKey, historyRevision, delta, state)
            latencies += System.nanoTime() - started
            historyRevision = (result as CodeModeRepositoryWrite.Committed).revision
        }
        return HistoryRun(historyKey, historyState, latencies)
    }

    private fun backup(repo: CodeModeDurableRepository, target: Path): Pair<Double, Long> {
        val started = System.nanoTime()
        if (repo is CodeModeSqliteTrialRepository) repo.backup(target)
        val elapsed = elapsedMs(started)
        val bytes = if (Files.exists(target)) Files.size(target) else 0L
        return elapsed to bytes
    }

    private fun sidecarBytes(location: CodeModeStateLocation): Long =
        listOf("-wal", "-shm").sumOf { suffix ->
            val path = location.dir.resolve("code-mode.db$suffix")
            if (Files.exists(path)) Files.size(path) else 0L
        }

    private fun reopenHistory(
        location: CodeModeStateLocation,
        sqlite: Boolean,
        key: String,
    ): CodeModeHistoryState? {
        val repo = openRepository(location, sqlite)
        return repo.use { it.readHistory(key) }
    }

    private data class HistoryRun(
        val key: String,
        val expected: CodeModeHistoryState,
        val latencies: List<Long>,
    )

    private fun readRecovery(location: CodeModeStateLocation, sqlite: Boolean): Int =
        if (sqlite) {
            val options = SqliteRepositoryOptions(clock = fixedClock)
            SqliteCodeModeRepository(location, json, options = options).use { repo ->
                repo.load().records.size
            }
        } else {
            FileCodeModeRepository(location, json, splice.core.util.LogSink {}).use { repo -> repo.load().records.size }
        }

    private fun directoryBytes(dir: Path): Long =
        if (Files.notExists(dir)) {
            0L
        } else {
            Files.walk(dir).use { walk ->
                walk.filter { Files.isRegularFile(it) }.toList().sumOf { Files.size(it) }
            }
        }

    private fun elapsedMs(startedNanos: Long): Double = (System.nanoTime() - startedNanos) / 1_000_000.0

    private fun Stats.toJson() = buildJsonObject {
        put("openMs", timings.openMs)
        put("loadMs", timings.loadMs)
        put("recoveryMs", timings.recoveryMs)
        put("commitP50Us", percentileUs(latencies.commit, 50))
        put("commitP95Us", percentileUs(latencies.commit, 95))
        put("historyP50Us", percentileUs(latencies.history, 50))
        put("historyP95Us", percentileUs(latencies.history, 95))
        put("walBytes", walBytes)
        put("backupMs", backup.ms)
        put("backupBytes", backup.bytes)
        put("storageBytes", storageBytes)
        put("restoredRecords", restoredRecords)
    }

    private fun percentileUs(values: List<Long>, percent: Int): Double {
        val sorted = values.sorted()
        val index = ((sorted.size - 1) * percent / 100)
        return sorted[index] / 1_000.0
    }

    private data class Stats(
        val timings: Timings,
        val latencies: Latencies,
        val backup: Backup,
        val walBytes: Long,
        val storageBytes: Long,
        val restoredRecords: Int,
    )

    private data class Timings(val openMs: Double, val loadMs: Double, val recoveryMs: Double)

    private data class Latencies(val commit: List<Long>, val history: List<Long>)

    private data class Backup(val ms: Double, val bytes: Long)
}

private const val CONVERSATIONS = 30
private const val RECORDS_PER_CONVERSATION = 4
private const val COMMIT_UPDATES = 60
private const val HISTORY_POSTS = 24
private const val PAYLOAD_CHARS = 1024
