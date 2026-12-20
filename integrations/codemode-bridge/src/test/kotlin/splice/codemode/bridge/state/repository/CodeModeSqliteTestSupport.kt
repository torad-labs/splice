package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.sqlite.SQLiteConfig
import splice.codemode.bridge.CodeModeDispatch
import splice.codemode.bridge.CodeModeDispatchStage
import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeIssuedStep
import splice.codemode.bridge.CodeModeJournaling
import splice.codemode.bridge.CodeModePending
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.CodeModeRecords
import splice.codemode.bridge.CodeModeResultSnapshot
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.history.CodeModeCallbackReceipt
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.durable.CodeModeHistoryDeltas
import splice.codemode.bridge.history.durable.CodeModeHistoryPrepared
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.stream.CodeModeSourceState
import splice.core.perf.InputDigest
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection

internal abstract class CodeModeSqliteTestSupport {
    protected val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    protected val fixedClock = WallClock { 10_000L }

    protected fun location(dir: Path, legacy: Path = dir.resolveSibling("legacy.json")): CodeModeStateLocation =
        CodeModeStateLocation(dir, legacy, CodeModeJournaling { true })

    protected fun repository(
        location: CodeModeStateLocation,
        options: SqliteRepositoryOptions = SqliteRepositoryOptions(clock = fixedClock),
    ): SqliteCodeModeRepository = SqliteCodeModeRepository(location, json, options = options)

    protected fun rawConnection(db: Path, busyTimeoutMs: Int = 50): Connection {
        val config = SQLiteConfig()
        config.setJournalMode(SQLiteConfig.JournalMode.WAL)
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL)
        config.setBusyTimeout(busyTimeoutMs)
        return config.createConnection("jdbc:sqlite:${db.toAbsolutePath()}")
    }

    protected fun richSnapshot(key: String, updatedAt: Long = 1_000L): CodeModeRecordSnapshot {
        val pending = CodeModePending("runtime-1", "client-1", "Read", buildJsonObject { put("path", "a") }, true)
        val base = CodeModeRecords.of(key, 1, updatedAt = updatedAt).snapshot()
        return base.copy(
            phase = CodeModePhase.LOST,
            error = "dispatch outcome unknown; source was not rerun",
            pending = listOf(pending),
            results = mapOf(
                "client-1" to CodeModeResultSnapshot(
                    output = "result-text",
                    isError = true,
                    media = listOf(JsonPrimitive("image-data")),
                    clientOutputDigest = "digest-1",
                    disposition = "TOOL_OUTPUT",
                    origin = "MCP",
                    payload = buildJsonObject { put("value", 1) },
                ),
            ),
            issued = listOf(CodeModeIssuedStep("request-digest", listOf(pending))),
            sessionId = "session-1",
            conversationId = "conversation-1",
            nativeBaseId = "native-base",
            postedOn = 42L,
            nativeCellId = "native-cell",
            nativeCompleted = true,
            dispatchStarted = true,
            revision = 7,
            dispatch = CodeModeDispatch(base.id, CodeModeDispatchStage.UNKNOWN),
            deliveredOnly = listOf(buildJsonObject { put("type", "function_call_output") }),
            sourceState = CodeModeSourceState(complete = true, itemComplete = true),
        )
    }

    protected fun historyItem(text: String) = buildJsonObject {
        put("type", "input_text")
        put("text", text)
    }

    protected fun callItem(id: String) = buildJsonObject {
        put("type", "function_call")
        put("call_id", id)
        put("name", "Read")
        put("arguments", "{}")
    }

    protected fun outputItem(id: String, text: String) = buildJsonObject {
        put("type", "function_call_output")
        put("call_id", id)
        put("output", text)
    }

    protected fun preparedEntry(
        prior: CodeModeHistoryState,
        draft: CodeModeLedgerEntry,
        base: CodeModeLedgerEntry? = prior.posts.firstOrNull(),
    ): Pair<CodeModeHistoryState, CodeModeHistoryPrepared> {
        val id = prior.nextId
        val revision = prior.revision + 1L
        val next = prior.copy(revision = revision, nextId = id + 1L, posts = emptyList(), memoryBytes = 0L)
        val prepared = CodeModeHistoryDeltas.prepare(next, draft.copy(id = id), base)
        val weight = CodeModeHistoryDeltas.weight(prepared.delta)
        val state = prior.copy(
            revision = revision,
            nextId = id + 1L,
            posts = listOf(prepared.entry) + prior.posts,
            memoryBytes = prior.memoryBytes + weight,
        )
        return state to prepared
    }

    protected fun historyChain(key: String): Pair<List<CodeModeHistoryPrepared>, CodeModeHistoryState> {
        var state = CodeModeHistoryState(key, emptyList(), nextId = 1L)
        val call = callItem("cb-1")
        val output = outputItem("cb-1", "accepted")
        val receipt = CodeModeCallbackReceipt(
            callDigest = InputDigest.hex(call),
            outputDigest = InputDigest.hex(output),
            media = listOf(JsonPrimitive("image-1")),
            isError = false,
        )
        val first = preparedEntry(
            state,
            CodeModeLedgerEntry(
                covered = listOf(historyItem("start"), call, output),
                sent = listOf(historyItem("start"), call, output),
                echoes = listOf(outputItem("cb-1", "echo")),
                callbacks = mapOf("cb-1" to receipt),
            ),
        )
        val deltas = mutableListOf(first.second)
        state = first.first
        val second = preparedEntry(
            state,
            CodeModeLedgerEntry(
                covered = state.posts.first().covered + historyItem("next"),
                sent = state.posts.first().sent + historyItem("next"),
                echoes = emptyList(),
                outputRecorded = true,
            ),
        )
        deltas += second.second
        state = second.first
        val branchBase = state.posts.last()
        val third = preparedEntry(
            state,
            CodeModeLedgerEntry(
                covered = branchBase.covered + historyItem("branch"),
                sent = branchBase.sent + historyItem("branch"),
                echoes = emptyList(),
                callbacks = mapOf("cb-1" to receipt.copy(isError = true)),
            ),
            base = branchBase,
        )
        deltas += third.second
        return deltas to third.first
    }

    protected fun appendChain(
        repo: CodeModeDurableRepository,
        key: String,
        deltas: List<CodeModeHistoryPrepared>,
        expected: CodeModeHistoryState,
    ) {
        var revision = 0L
        for (delta in deltas) {
            val result = repo.appendHistory(
                key,
                revision,
                delta,
                CodeModeHistoryState(key, expected.posts, expected.nextId, revision = delta.delta.revision),
            )
            assertEquals(CodeModeRepositoryWrite.Committed(delta.delta.revision), result)
            revision = delta.delta.revision
        }
    }

    protected fun rowValues(rows: CodeModeRepositoryRows): List<Long> = listOf(
        rows.executionConversations,
        rows.executionRecords,
        rows.expiredMarkers,
        rows.historyConversations,
        rows.historyPosts,
    )

    protected fun assertOwnerOnly(file: Path) {
        assertTrue(Files.exists(file), "$file exists")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    protected fun assertOwnerOnlyDirectory(path: Path) {
        assertTrue(Files.isDirectory(path), "$path is a directory")
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
    }

    protected fun expired(key: String, digest: String, at: Long) =
        CodeModeExpiredSnapshot(key, digest, setOf("r1"), at)
}
