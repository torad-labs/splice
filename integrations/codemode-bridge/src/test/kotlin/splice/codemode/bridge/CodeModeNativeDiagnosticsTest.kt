// NEW: native rejection reasons and request-local placement evidence cannot claim edits or leak wire data.
package splice.codemode.bridge

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.history.CodexCodeModeHistory
import splice.codemode.bridge.state.CodeModeHistoryIndex
import splice.codemode.bridge.state.CodeModeNativeChain
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.diagnostics.CodeModeHistoryLog
import splice.codemode.bridge.state.diagnostics.CodeModeNativeBranch
import splice.codemode.bridge.state.diagnostics.CodeModeNativeEvidenceCapture
import splice.codemode.bridge.state.diagnostics.CodeModeNativeRejection
import splice.core.perf.InputDigest
import splice.upstream.RoundBody
import splice.upstream.codemode.CodeModeResult
import java.nio.file.Files
import java.nio.file.Path

internal class CodeModeNativeDiagnosticsTest {
    private val history = CodexCodeModeHistory(Json)
    private val first = item("""{"role":"user","content":"synthetic first request"}""")
    private val native = listOf(
        item("""{"type":"reasoning","id":"synthetic-reason","encrypted_content":"synthetic encrypted bytes"}"""),
        item("""{"type":"tool_search_call","call_id":"synthetic-search","arguments":"{}"}"""),
        item("""{"type":"tool_search_output","call_id":"synthetic-search","tools":[{"name":"Unused"}]}"""),
    )

    @Test
    fun `an absent native placement failure is not reported as a proven edit`() {
        val (_, restored) = unplaceable()
        assertEquals(CodeModeNativeBranch.ABSENT, restored.nativeRejection?.branch)
        assertEquals("code-mode native discovery history could not be placed: absent", restored.error)
    }

    @Test
    fun `an unplaceable native logs only numeric scope and fixed witness categories`() {
        val (active, restored) = unplaceable()
        assertEquals(
            "session none native_following=present native_branch=absent " +
                "native_owner_depth=0 native_bounds_lo=0 native_bounds_hi=4 " +
                "native_witness_source=source native_witness_kind=unknown native_witness_resolved=false " +
                "native_expected_occurrences=3 native_actual_occurrences=0",
            CodeModeHistoryLog.context(active, checkNotNull(restored.nativeRejection)),
        )
    }

    @Test
    fun `pre-v5 replay conflicts do not claim a proven client edit`() {
        val latest = item("""{"role":"user","content":"synthetic latest"}""")
        val baseline = listOf(first) + native + latest
        val original = record(baseline, "legacy-v4")
        val state = original.state.copy(
            origin = original.origin.copy(
                baseline = original.origin.baseline.copy(
                    metadataVersion = 4,
                    inputDigest = InputDigest.hex(JsonArray(baseline)),
                    logicalDigest = InputDigest.hex(JsonArray(listOf(first, latest))),
                ),
            ),
        )
        val legacy = state.live()
        val changed = JsonObject(native.first().jsonObject + ("encrypted_content" to JsonPrimitive("changed")))
        val client = listOf(first, changed) + native.drop(1) + latest + callbacks(legacy)
        assertEquals(
            "code-mode native replay conflicts with its captured baseline",
            history.restoreBaseline(body(client), legacy).error,
        )
    }

    @Test
    fun `every native branch has one pinned reason`() {
        assertEquals(
            mapOf(
                "nativeOrder" to "code-mode native discovery history was edited: nativeOrder",
                "absent" to "code-mode native discovery history could not be placed: absent",
                "counted" to "code-mode native discovery history could not be placed: counted",
                "payload" to "code-mode native discovery history was edited: payload",
                "unexpected-offset" to
                    "code-mode native discovery history conflicts with its captured position: unexpected-offset",
            ),
            CodeModeNativeBranch.entries.associate { it.wire to it.reason() },
        )
    }

    @Test
    fun `resolved witness kinds never log arbitrary captured type text`() {
        val privateKind = "synthetic-private-type-text"
        val follower = JsonObject(
            mapOf("type" to JsonPrimitive(privateKind), "content" to JsonPrimitive("private bytes")),
        )
        val active = record(listOf(first) + native + follower, "private-record")
        val codec = CodexCodeModeHistoryCodec(Json)
        val projection = codec.conversation(codec.projection.project(JsonArray(listOf(first) + native + follower))).body
        val index = CodeModeHistoryIndex(projection.logicalItems, codec)
        val evidence = CodeModeNativeEvidenceCapture.capture(index, active, active, active.carry.segments.first(), 0..2)
        val line = CodeModeHistoryLog.context(
            active,
            CodeModeNativeRejection(true, CodeModeNativeBranch.ABSENT, evidence),
        )
        assertTrue(line.contains("native_witness_kind=other native_witness_resolved=true"))
        assertTrue(privateKind !in line && "private bytes" !in line && "private-record" !in line)
    }

    @Test
    fun `a missing restored ancestor cannot turn unchanged native occurrences into an edit`(@TempDir dir: Path) {
        val middle = item("""{"role":"user","content":"synthetic middle"}""")
        val latest = item("""{"role":"user","content":"synthetic latest"}""")
        val baseline = listOf(first) + native + middle + native + latest
        val captured = record(baseline, "survivor")
        val shortened = captured.carry.copy(segments = captured.carry.segments.drop(1))
        val delta = captured.state.copy(carry = shortened).live().also {
            it.update { copy(replayAnchors = captured.replayAnchors, nativeBaseId = "missing-parent") }
        }
        val file = dir.resolve("partial-chain.jsonl")
        val saved = CodeModePersistedState(records = listOf(delta.snapshot()))
        Files.writeString(file, Json.encodeToString(saved) + "\n")
        val loaded = CodeModeStateJournal.read(file, Json).records.single().restore()
        CodeModeNativeChain.link(listOf(loaded))
        assertEquals(null, loaded.nativeParent)
        assertEquals("missing-parent", loaded.nativeBaseId)
        val client = baseline + callbacks(captured)
        val restored = history.restoreBaseline(body(client), loaded)
        assertEquals(CodeModeNativeBranch.UNEXPECTED, restored.nativeRejection?.branch)
        assertEquals(
            "code-mode native discovery history conflicts with its captured position: unexpected-offset",
            restored.error,
            "partial record retention cannot prove that the byte-unchanged client edited native history",
        )
    }

    @Test
    fun `a genuine extra occurrence inside a complete captured slot still reports an edit`() {
        val latest = item("""{"role":"user","content":"synthetic latest"}""")
        val baseline = listOf(first) + native + latest
        val active = record(baseline, "complete")
        val client = listOf(first) + native + native.first() + latest + callbacks(active)
        val restored = history.restoreBaseline(body(client), active)
        assertEquals(CodeModeNativeBranch.NATIVE_ORDER, restored.nativeRejection?.branch)
        assertEquals("code-mode native discovery history was edited: nativeOrder", restored.error)
    }

    @Test
    fun `missing ancestry cannot prove an order edit across an unresolved opaque witness`(@TempDir dir: Path) {
        val latest = item("""{"role":"user","content":"synthetic latest"}""")
        val older = record(listOf(first), "older")
        val oldOutput = item("""{"type":"custom_tool_call_output","call_id":"older","output":"done"}""")
        val baseline = listOf(first) + native + older.origin.outer + oldOutput + native + latest
        val captured = record(baseline, "survivor")
        val shortened = captured.carry.copy(segments = captured.carry.segments.drop(1))
        val delta = captured.state.copy(carry = shortened).live().also {
            it.update { copy(replayAnchors = captured.replayAnchors, nativeBaseId = "missing-parent") }
        }
        val file = dir.resolve("partial-opaque-chain.jsonl")
        val saved = Json.encodeToString(CodeModePersistedState(records = listOf(delta.snapshot())))
        Files.writeString(file, saved + "\n")
        val loaded = CodeModeStateJournal.read(file, Json).records.single().restore()
        CodeModeNativeChain.link(listOf(loaded))
        val client = listOf(first) + native + callbacks(older) + native + latest + callbacks(captured)
        val restored = history.restoreBaseline(body(client), loaded)
        assertNull(restored.bodyJson, "incomplete placement must remain rejected")
        assertEquals(CodeModeNativeBranch.COUNT, restored.nativeRejection?.branch)
        assertEquals(
            "code-mode native discovery history could not be placed: counted",
            restored.error,
            "ordinary callbacks and missing parent state cannot certify an edited complete sequence",
        )
    }

    @Test
    fun `a captured tail permutation is rejected despite uncaptured response commentary`() {
        val baseline = listOf(first) + native
        val active = record(baseline, "captured-tail")
        for (width in listOf(0, 1, 3)) {
            active.update {
                val tail = List(width) { at ->
                    item("""{"role":"assistant","content":"synthetic commentary $at"}""")
                }
                copy(carry = carry.copy(continuity = tail))
            }
            assertNull(history.restoreBaseline(body(baseline + callbacks(active)), active).error)
            val reordered = listOf(first) + native.drop(1) + native.first() + callbacks(active)
            val rejected = history.restoreBaseline(body(reordered), active)
            assertNull(rejected.body)
            assertEquals(CodeModeNativeBranch.NATIVE_ORDER, rejected.nativeRejection?.branch)
        }
    }

    @Test
    fun `captured native continuity at a shortened raw callback bound still places`() {
        val codec = CodexCodeModeHistoryCodec(Json)
        val earlier = retainedRecord(listOf(first), "prefix-first", emptyList())
        val prefix = listOf(first, earlier.origin.outer, codec.customOutput(earlier))
        val second = retainedRecord(prefix, "prefix-second", listOf(earlier))
        val between = item("""{"type":"reasoning","id":"synthetic-between","encrypted_content":"synthetic between"}""")
        val captured = listOf(first, native.first()) + prefix.drop(1) +
            listOf(between, native.first(), second.origin.outer, codec.customOutput(second))
        val response = item("""{"type":"reasoning","id":"synthetic-tail","encrypted_content":"synthetic tail"}""")
        val carrier = retainedRecord(captured, "omitted-carrier", listOf(earlier, second), 0).apply {
            update { copy(carry = carry.copy(replay = listOf(CodeModeNativeSegment(0, listOf(response))))) }
        }
        val completed = listOf(earlier, second, carrier)
        val source = captured + listOf(response, carrier.origin.outer, codec.customOutput(carrier))
        val linked = retainedRecord(source, "shortened-tail", completed).apply {
            update { copy(phase = CodeModePhase.ACTIVE) }
        }
        val active = CodeModeNativeChain.snapshot(linked, setOf(linked.id)).restore()
        val client = listOf(first, native.first()) + callbacks(earlier) + between +
            callbacks(second) + callbacks(active)
        val rewrite = history.canonicalize(body(client), completed, emptyMap(), active)
        assertNull(active.nativeParent)
        assertNull(history.restoreBaseline(checkNotNull(rewrite.body), active).error)
    }

    private fun unplaceable(): Pair<CodeModeRecord, CodeModeRewrite> {
        val middle = item("""{"role":"user","content":"synthetic private middle"}""")
        val latest = item("""{"role":"user","content":"synthetic latest"}""")
        val old = record(listOf(first), "old")
        val oldOutput = item("""{"type":"custom_tool_call_output","call_id":"old","output":"done"}""")
        val baseline = listOf(first, old.origin.outer, oldOutput) + native + middle + latest
        val active = record(baseline, "absent")
        val client = listOf(first) + callbacks(old) + latest + callbacks(active)
        return active to history.restoreBaseline(body(client), active)
    }

    private fun retainedRecord(
        items: List<JsonElement>,
        id: String,
        completed: List<CodeModeRecord>,
        callbacks: Int = 1,
    ): CodeModeRecord {
        val boundary = checkNotNull(history.anchoredBoundary(body(items), completed))
        val capture = CodeModeNativeChain.capture(boundary.nativeSegments, completed.lastOrNull())
        return record(items, id, callbacks).also {
            it.update { copy(replayAnchors = boundary.replayAnchors, carry = carry.copy(segments = capture.segments)) }
            it.live.nativeParent = capture.parent
            it.update {
                copy(
                    nativeBaseId = capture.parent?.id,
                    phase = CodeModePhase.COMPLETED,
                    progress = progress.copy(output = "synthetic result"),
                )
            }
        }
    }

    private fun record(items: List<JsonElement>, id: String, callbacks: Int = 1): CodeModeRecord {
        val boundary = checkNotNull(history.anchoredBoundary(body(items), emptyList()))
        val outer = item(
            """{"type":"custom_tool_call","call_id":"$id","name":"exec","input":"return 'synthetic';"}""",
        ).jsonObject
        return CodeModeRecordState(
            id = id,
            key = "synthetic-conversation",
            phase = CodeModePhase.ACTIVE,
            origin = CodeModeOrigin(
                outer = outer,
                outerCallId = id,
                source = "return 'synthetic';",
                baseline = CodeModeBaseline(
                    inputCount = boundary.fullCount,
                    inputDigest = boundary.fullDigest,
                    logicalCount = boundary.logicalCount,
                    logicalDigest = boundary.logicalDigest,
                    metadataVersion = CODE_MODE_METADATA_VERSION,
                ),
            ),
            progress = CodeModeProgress(updatedAt = 0, lastDigest = "synthetic-request"),
            carry = CodeModeNativeContinuity(boundary.nativeSegments, emptyList(), emptyList()),
        ).live().also {
            it.update { copy(replayAnchors = boundary.replayAnchors) }
            repeat(callbacks) { _ ->
                it.update {
                    val pendingCall =
                        CodeModePending("runtime-$id", "callback-$id", "Read", JsonObject(emptyMap()), true)
                    copy(progress = progress.copy(pending = progress.pending + pendingCall))
                }
                it.update {
                    val nextAccepted = accepted.accepting(
                        mapOf("callback-$id" to CodeModeResult("callback-$id", "synthetic result")),
                        emptyMap(),
                    )
                    copy(accepted = nextAccepted)
                }
            }
        }
    }

    private fun callbacks(record: CodeModeRecord): List<JsonElement> = listOf(
        item("""{"type":"function_call","call_id":"callback-${record.id}","name":"Read","arguments":"{}"}"""),
        item("""{"type":"function_call_output","call_id":"callback-${record.id}","output":"synthetic result"}"""),
    )

    private fun body(items: List<JsonElement>): CodeModeBody =
        CodeModeBody(RoundBody.Tree(JsonObject(mapOf("input" to JsonArray(items)))), Json)

    private fun item(text: String): JsonElement = Json.parseToJsonElement(text)
}
