package splice.codemode.bridge

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.state.CodeModeHistoryAnchor
import splice.codemode.bridge.state.CodeModeJournalEncoding
import splice.codemode.bridge.state.CodeModeNativeChain
import splice.codemode.bridge.state.CodeModeNativeCopies
import splice.codemode.bridge.state.CodeModeReplayAnchors
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.lease.CodeModeOwnerExit
import splice.codemode.bridge.stream.CodeModeSourceState
import splice.codemode.bridge.stream.CodeModeSourceUsage
import splice.codemode.bridge.stream.batch.CodeModeNativeBatch
import java.nio.file.Path

/** Proves the immutable durable value carries every serialized field losslessly through copy, restore and the
 *  file repository, and that runtime charges and live handles never enter that value. */
class CodeModeDurableValueRoundTripTest {
    private val codec = Json { encodeDefaults = true }

    @TempDir
    lateinit var dir: Path

    @Test
    fun `immutable snapshot restores every durable field losslessly`() {
        val original = fullSnapshot()
        assertEquals(original, codec.decodeFromString<CodeModeRecordSnapshot>(codec.encodeToString(original)))
        assertEquals(original, original.restore().snapshot())
        assertEquals(
            codec.encodeToJsonElement(original),
            codec.encodeToJsonElement(original.restore().snapshot()),
        )
    }

    @Test
    fun `journal patch round trips every durable field through the file adapter`() {
        val file = dir.resolve("round-trip.jsonl")
        val original = fullSnapshot()
        val prior = CodeModePersistedState(records = listOf(original))
        CodeModeStateJournal.write(file, CodeModeStateJournal.encode("alpha", null, prior, codec))
        assertEquals(original, CodeModeStateJournal.read(file, codec).records.single())

        val next = secondSnapshot(original)
        val patch = CodeModeStateJournal.encode(
            "alpha",
            prior,
            CodeModePersistedState(records = listOf(next)),
            codec,
            file,
        )
        CodeModeStateJournal.write(file, patch)
        val loaded = CodeModeStateJournal.read(file, codec)
        assertEquals(next, loaded.records.single())
        assertEquals(codec.encodeToJsonElement(next), codec.encodeToJsonElement(loaded.records.single()))
    }

    @Test
    fun `every formerly mutable snapshot field participates in equality and copy`() {
        val original = fullSnapshot()
        val changed = listOf(
            "dispatch" to original.copy(dispatch = null),
            "revision" to original.copy(revision = 43),
            "completionError" to original.copy(completionError = "other"),
            "issued" to original.copy(issued = emptyList()),
            "sessionId" to original.copy(sessionId = "other-session"),
            "conversationId" to original.copy(conversationId = "other-conversation"),
            "nativeBaseId" to original.copy(nativeBaseId = "other-parent"),
            "postedOn" to original.copy(postedOn = 99),
            "nativeCellId" to original.copy(nativeCellId = "other-cell"),
            "nativeCompleted" to original.copy(nativeCompleted = false),
            "dispatchStarted" to original.copy(dispatchStarted = false),
            "nativeBatch" to original.copy(nativeBatch = null),
            "deliveredOnly" to original.copy(deliveredOnly = emptyList()),
            "nativeOutput" to original.copy(nativeOutput = JsonPrimitive("other-output")),
            "nativeNotifications" to original.copy(nativeNotifications = emptyList()),
            "replayAnchors" to original.copy(replayAnchors = null),
            "sourceState" to original.copy(sourceState = null),
            "nativeAfterExec" to original.copy(nativeAfterExec = null),
        )
        changed.forEach { (field, value) ->
            assertFalse(CodeModeJournalEncoding.same(original, value), "$field must distinguish values")
            assertFalse(original == value, "$field must participate in value equality")
        }
        assertEquals(original, original.copy(output = "changed output").copy(output = original.output))
        assertTrue(CodeModeJournalEncoding.same(original, original.copy()))
    }

    @Test
    fun `copy and native normalization preserve every formerly mutable snapshot field`() {
        val original = fullSnapshot()
        val copied = original.copy(output = "changed output")
        assertEquals(original.withOutput("changed output"), copied)
        for (field in durableNames()) {
            if (field == "output") continue
            assertEquals(
                codec.encodeToJsonElement(original).jsonObject[field],
                codec.encodeToJsonElement(copied).jsonObject[field],
                "copy must preserve $field",
            )
        }

        val duplicate = CodeModeNativeSegment(
            0,
            listOf(JsonPrimitive("first"), JsonPrimitive("first"), JsonPrimitive("second")),
        )
        val withDuplicates = original.copy(
            nativeSegments = listOf(duplicate, duplicate.copy(logicalOffset = 1)),
            nativeOutput = JsonArray(listOf(JsonPrimitive("first"), JsonPrimitive("first"), JsonPrimitive("second"))),
        )
        val normalized = CodeModeNativeCopies.dropped(withDuplicates)
        assertEquals(
            listOf(
                listOf(JsonPrimitive("first"), JsonPrimitive("second")),
                listOf(JsonPrimitive("first"), JsonPrimitive("second")),
            ),
            normalized.nativeSegments.map(CodeModeNativeSegment::items),
        )
        for (field in durableNames()) {
            if (field in setOf("nativeSegments", "nativeOutput")) continue
            assertEquals(
                codec.encodeToJsonElement(withDuplicates).jsonObject[field],
                codec.encodeToJsonElement(normalized).jsonObject[field],
                "normalization must preserve $field",
            )
        }
    }

    @Test
    fun `retention snapshot preserves every durable field while inheriting a parent's history`() {
        val parent = CodeModeRecords.of("alpha", 1)
        parent.update {
            copy(
                phase = CodeModePhase.COMPLETED,
                progress = progress.copy(output = "parent"),
                carry = carry.copy(segments = listOf(CodeModeNativeSegment(0, listOf(JsonPrimitive("p0"))))),
            )
        }
        val child = CodeModeRecords.of("alpha", 2)
        child.live.nativeParent = parent
        child.update {
            copy(
                phase = CodeModePhase.COMPLETED,
                progress = progress.copy(
                    output = "child",
                    completionError = "completion",
                    nativeOutput = JsonPrimitive("native-out"),
                    nativeNotifications = listOf(JsonPrimitive("notif")),
                ),
                carry = carry.copy(
                    segments = listOf(CodeModeNativeSegment(0, listOf(JsonPrimitive("c0")))),
                    continuity = listOf(JsonPrimitive("continuity")),
                    replay = listOf(CodeModeNativeSegment(0, listOf(JsonPrimitive("replay")))),
                    nativeAfterExec = listOf(JsonPrimitive("after")),
                ),
                nativeBaseId = parent.id,
                sessionId = "session-1",
                conversationId = "conversation-1",
                issued = listOf(CodeModeIssuedStep("digest", emptyList())),
                sourceState = CodeModeSourceState(complete = true, consumed = true),
                postedOn = 42,
                nativeCellId = "cell-1",
                nativeCompleted = true,
                dispatchStarted = true,
                dispatch = CodeModeDispatch(child.id, CodeModeDispatchStage.SETTLED),
                replayAnchors = CodeModeReplayAnchors(CodeModeHistoryAnchor("base", 1), emptyMap()),
                deliveredOnly = listOf(JsonPrimitive("receipt")),
                nativeBatch = CodeModeNativeBatch(ownerId = "alpha-s2", ordinal = 0, settled = true),
            )
        }
        val expected = child.snapshot().copy(
            revision = child.state.revision + 1,
            nativeSegments = CodeModeNativeChain.replay(child),
            nativeBaseId = null,
        )
        val promoted = CodeModeNativeChain.snapshot(child, retained = emptySet())
        assertEquals(expected, promoted)
        assertNull(promoted.nativeBaseId)
        assertEquals(child.snapshot(), CodeModeNativeChain.snapshot(child, retained = setOf(parent.id)))
    }

    @Test
    fun `live handle keeps runtime state and heap accounting out of the durable value`() {
        val record = CodeModeRecords.of("alpha", 1).apply {
            update { copy(phase = CodeModePhase.COMPLETED, progress = progress.copy(output = "done")) }
        }
        val before = record.snapshot()
        record.live.saveGeneration = 7
        record.live.cellIdleSince = 11
        record.live.cellBorrowers = 2
        record.live.cellLastAliveAt = 12
        record.live.cellOwner = CodeModeOwnerExit { true }
        record.live.subagent = true
        record.live.cellStartedAt = 13
        record.live.nativeRuntime = true
        record.live.runtimeDispatching = true
        record.live.retainedBytes = 4096
        val after = record.snapshot()
        assertEquals(before, after)
        assertEquals(codec.encodeToJsonElement(before), codec.encodeToJsonElement(after))

        val restored = after.restore()
        assertNull(restored.live.cellStartedAt)
        assertNull(restored.live.retainedBytes)
        assertNull(restored.live.sourceEnd)
        assertFalse(restored.live.subagent)
        assertEquals(0, restored.live.cellBorrowers)

        val saved = after.copy(output = "other")
        assertNull(saved.retainedBytes)
        assertNull(saved.heapLease)
        saved.live.retainedBytes = 128
        assertEquals(before, after)
        assertNotNull(after.live)
    }

    private fun CodeModeRecordSnapshot.withOutput(value: String): CodeModeRecordSnapshot = copy(output = value)

    private fun durableNames(): List<String> =
        codec.encodeToJsonElement(CodeModeRecords.of("alpha", 1).snapshot()).jsonObject.keys.toList()

    private fun fullSnapshot(): CodeModeRecordSnapshot {
        val pending = pending()
        return CodeModeRecordSnapshot(
            id = "alpha-s1",
            revision = 42,
            dispatch = CodeModeDispatch("alpha-s1", CodeModeDispatchStage.SETTLED),
            key = "alpha",
            outer = buildJsonObject {
                put("type", "custom_tool_call")
                put("call_id", "outer")
                put("input", "script")
            },
            outerCallId = "outer",
            source = "text('alpha/1')",
            phase = CodeModePhase.COMPLETED,
            pending = listOf(pending),
            results = mapOf("client-1" to resultSnapshot()),
            output = "done",
            error = null,
            totalCalls = 2,
            rounds = 3,
            updatedAt = 1_790_000_000_001L,
            lastDigest = "digest-alpha",
            baselineInputCount = 8,
            baselineInputDigest = "input-digest",
            metadataVersion = CODE_MODE_METADATA_VERSION,
            baselineLogicalCount = 9,
            baselineLogicalDigest = "logical-digest",
            nativeSegments = listOf(CodeModeNativeSegment(0, listOf(JsonPrimitive("native-1")))),
            continuity = listOf(buildJsonObject { put("type", "message") }),
            continuityReplay = listOf(CodeModeNativeSegment(1, listOf(JsonPrimitive("replay")))),
            completionError = "completion error",
            issued = listOf(issued(pending)),
            sessionId = "session-1",
            conversationId = "conversation-1",
            nativeBaseId = "parent-1",
            postedOn = 81,
            nativeCellId = "cell-1",
            nativeCompleted = true,
            dispatchStarted = true,
            nativeBatch = nativeBatch(),
            deliveredOnly = listOf(buildJsonObject { put("type", "custom_tool_call_output") }),
            nativeOutput = buildJsonObject { put("type", "reasoning"); put("id", "native-output") },
            nativeNotifications = listOf(buildJsonObject { put("type", "custom_tool_call_output") }),
            replayAnchors = anchors(),
            sourceState = sourceState(),
            nativeAfterExec = listOf(buildJsonObject { put("type", "reasoning"); put("id", "after-exec") }),
        )
    }

    private fun pending() = CodeModePending(
        runtimeId = "runtime-1",
        clientId = "client-1",
        name = "Read",
        arguments = buildJsonObject { put("path", "a.txt") },
        exposed = true,
    )

    private fun resultSnapshot() = CodeModeResultSnapshot(
        output = "result text",
        isError = false,
        media = listOf(buildJsonObject { put("type", "input_text"); put("text", "media") }),
        clientOutputDigest = "client-digest",
        disposition = "TOOL_OUTPUT",
        origin = "MCP",
        payload = buildJsonObject { put("value", 4) },
    )

    private fun issued(pending: CodeModePending) = CodeModeIssuedStep(
        requestDigest = "request-digest",
        calls = listOf(pending),
        deliveredText = "delivered prose",
        deliveredNative = listOf(buildJsonObject { put("type", "message") }),
    )

    private fun anchors() = CodeModeReplayAnchors(
        baseline = CodeModeHistoryAnchor("baseline-digest", 2, logicalTail = 1),
        native = mapOf(3 to CodeModeHistoryAnchor("native-digest", 4)),
        nativeFollowing = mapOf(5 to CodeModeHistoryAnchor("following-digest", 6)),
        client = CodeModeClientStart(7, "client-start-digest"),
    )

    private fun sourceState() = CodeModeSourceState(
        complete = true,
        usage = CodeModeSourceUsage(
            inputTokens = 10,
            outputTokens = 20,
            cachedTokens = 3,
            reasoningTokens = 4,
            cacheWriteTokens = 5,
            recordedOutputTokens = 6,
            cacheWriteHourlyTokens = 7,
        ),
        consumed = true,
        itemComplete = true,
    )

    private fun nativeBatch() = CodeModeNativeBatch(
        ownerId = "alpha-s1",
        ordinal = 1,
        dispatched = true,
        size = 2,
        settled = true,
        items = listOf(buildJsonObject { put("type", "message") }),
    )

    private fun secondSnapshot(original: CodeModeRecordSnapshot): CodeModeRecordSnapshot = original.copy(
        completionError = "other completion error",
        issued = emptyList(),
        sessionId = "session-2",
        conversationId = "conversation-2",
        nativeBaseId = "parent-2",
        postedOn = 82,
        nativeCellId = "cell-2",
        nativeCompleted = false,
        dispatchStarted = false,
        nativeBatch = original.nativeBatch?.copy(settled = false, dispatched = false),
        deliveredOnly = emptyList(),
        nativeOutput = JsonPrimitive("other native output"),
        nativeNotifications = emptyList(),
        replayAnchors = original.replayAnchors?.copy(baseline = CodeModeHistoryAnchor(null, 0)),
        sourceState = original.sourceState?.copy(consumed = false),
        nativeAfterExec = JsonArray(emptyList()),
    )
}
