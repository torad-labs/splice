// NEW: a journal whose records stored one native item many times at a slot loads with it once and is rewritten.
package splice.codemode.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.codemode.bridge.state.CodeModeCellPatch
import splice.codemode.bridge.state.CodeModeHistoryAnchor
import splice.codemode.bridge.state.CodeModeJournalEncoding
import splice.codemode.bridge.state.CodeModeReplayAnchors
import splice.codemode.bridge.state.CodeModeStateDirectory
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.CodeModeStatePatch
import splice.codemode.bridge.stream.CodeModeSourceState
import splice.core.memory.HeapBudget
import splice.upstream.codemode.CodeModeResult
import java.nio.file.Files
import java.nio.file.Path

// Past the journal's 8 MiB compaction floor with the copies, far under it without them.
private const val COPIES = 150
private const val ENCRYPTED_CHARS = 64 * 1024
private const val MAX_REWRITTEN_BYTES = 512L * 1024

/**
 * Oct 4: one claudex conversation's journal held 38.7 MB of live cells, 18,140 native items with 19 distinct
 * in its last root, stored before the rewrite posted each item once. Its live bytes were the file's own size,
 * so the 4x rule never rewrote it, and retention keeps a conversation in use.
 */
internal class CodeModeNativeCopiesTest : CodeModeBridgeTestSupport() {
    private val big = reasoning("rs-big", "e".repeat(ENCRYPTED_CHARS))
    private val small = reasoning("rs-small", "s")

    @ParameterizedTest(name = "patched after its checkpoint: {0}")
    @ValueSource(booleans = [false, true])
    fun `a record that stored one item many times at a slot loads with it once and its journal is rewritten`(
        patched: Boolean,
    ) {
        val copied = record(
            listOf(
                CodeModeNativeSegment(1, List(COPIES) { listOf(big, small) }.flatten()),
                CodeModeNativeSegment(1, listOf(small)),
                // The same bytes at another slot are history of their own, and stay.
                CodeModeNativeSegment(3, listOf(big)),
            ),
        )
        val store = store().also { it.load() }
        store.save(listOf(copied), emptyList())
        if (patched) {
            copied.update { copy(progress = progress.copy(output = "again")) }
            store.save(listOf(copied), emptyList(), dirtyKeys = setOf(copied.key), changedRecord = copied)
        }
        val file = journal()
        assertEquals(if (patched) 2 else 1, lines(file), "the journal before load")

        val loaded = store().load().records.single()

        assertEquals(listOf(1 to 2, 3 to 1), loaded.nativeSegments.map { it.logicalOffset to it.items.size })
        val kept = listOf(CodeModeNativeSegment(1, listOf(big, small)), CodeModeNativeSegment(3, listOf(big)))
        val expected = copied.snapshot().copy(nativeSegments = kept)
        assertTrue(CodeModeJournalEncoding.same(expected, loaded), "every other field is the stored one")
        assertEquals(1, lines(file), "the journal is rewritten as one checkpoint")
        assertTrue(Files.size(file) < MAX_REWRITTEN_BYTES, "the journal stayed ${Files.size(file)} bytes")
    }

    @ParameterizedTest(name = "flattened image in a patch: {0}")
    @ValueSource(booleans = [false, true])
    fun `a saved cell without posted history restores the image and caption in both output forms`(patched: Boolean) {
        val heap = HeapBudget(Long.MAX_VALUE, 96L * 1024 * 1024)
        val directory = CodeModeStateDirectory(Files.createDirectories(stateFiles.dir), Json, {}, heap)
        val file = directory.path("alpha")
        val url = CodeModeImageSamples.jpeg
        fun image(value: String) = buildJsonObject {
            put("type", "input_image")
            put("image_url", value)
            put("detail", "high")
        }
        val whole = CodeModeImageSamples.intact
        val cut = whole.dropLast(48) + " [truncated 48 chars]"
        val saved = JsonArray(listOf(image("$url\ncaption"), image(CodeModeImageSamples.excerpt), image(cut)))
        val initial = record(emptyList())
        initial.update {
            val supplied = mapOf("shot" to CodeModeResult("shot", cut))
            copy(accepted = accepted.accepting(supplied, mapOf("shot" to listOf(image(whole)))))
        }
        if (!patched) {
            initial.update { copy(progress = progress.copy(nativeOutput = saved)) }
            initial.update { copy(progress = progress.copy(output = saved.toString())) }
        }
        val state = CodeModePersistedState(records = listOf(initial.snapshot()))
        CodeModeStateJournal.write(file, Json.encodeToString(state))
        if (patched) {
            val fields = buildJsonObject { put("nativeOutput", saved); put("output", saved.toString()) }
            val patch = CodeModeStatePatch("alpha", listOf(CodeModeCellPatch(initial.id, fields)), emptyList())
            CodeModeStateJournal.write(file, Json.encodeToString(patch))
        }

        val resumed = directory.restore("alpha").records.single().restore()
        val caption = buildJsonObject { put("type", "input_text"); put("text", "caption") }
        val notice = buildJsonObject { put("type", "input_text"); put("text", CodeModeImageSamples.NOTICE) }
        val expected = JsonArray(listOf(image(url), caption, notice, image(whole)))
        assertEquals(expected, resumed.progress.nativeOutput)
        assertEquals(expected.toString(), resumed.progress.output)
    }

    @ParameterizedTest(name = "oversized output in a patch: {0}")
    @ValueSource(booleans = [false, true])
    fun `a saved script resumes within budget without a matching posted request`(patched: Boolean) {
        // Enough to read the old record, but not to re-encode thousands of individual text objects.
        val heap = HeapBudget(Long.MAX_VALUE, 96L * 1024 * 1024)
        val directory = CodeModeStateDirectory(Files.createDirectories(stateFiles.dir), Json, {}, heap)
        val file = directory.path("alpha")
        val piece = buildJsonObject { put("type", "input_text"); put("text", "x") }
        val items = JsonArray(List(16_385) { piece })
        val original = record(emptyList()).apply {
            update { copy(progress = progress.copy(nativeOutput = items)) }
            update { copy(progress = progress.copy(output = items.toString())) }
        }.snapshot()
        val initial = if (patched) record(emptyList()).snapshot() else original
        CodeModeStateJournal.write(file, Json.encodeToString(CodeModePersistedState(records = listOf(initial))))
        if (patched) {
            val fields = buildJsonObject { put("nativeOutput", items); put("output", original.output) }
            val patch = CodeModeStatePatch("alpha", listOf(CodeModeCellPatch(original.id, fields)), emptyList())
            CodeModeStateJournal.write(file, Json.encodeToString(patch))
        }

        val resumed = directory.restore("alpha").records.single().restore()
        val expected = JsonPrimitive("x\n".repeat(16_384) + "x")
        assertEquals(expected, resumed.progress.nativeOutput as? JsonPrimitive)
        assertEquals(expected.toString(), resumed.progress.output)
    }

    private fun record(natives: List<CodeModeNativeSegment>) = CodeModeRecords.of("alpha", 3).apply {
        update {
            copy(
                phase = CodeModePhase.COMPLETED,
                progress = progress.copy(output = "done"),
                carry = carry.copy(segments = natives),
                sessionId = "session",
                conversationId = "conversation",
                nativeBaseId = "alpha-s2",
                issued = issued + CodeModeIssuedStep("request", emptyList()),
            )
        }
        update {
            val nextReplayAnchors = CodeModeReplayAnchors(
                CodeModeHistoryAnchor("base", 1),
                mapOf(1 to CodeModeHistoryAnchor("rs", 1)),
            )
            copy(replayAnchors = nextReplayAnchors)
        }
        update { copy(sourceState = CodeModeSourceState(complete = true, consumed = true)) }
    }

    private fun store() = CodexCodeModeStore(stateLocation(), Json { encodeDefaults = true }, {})

    private fun journal(): Path = Files.list(stateLocation().dir).use { files ->
        files.toList().single { it.fileName.toString().endsWith(".jsonl") }
    }

    private fun lines(file: Path): Int = Files.readAllLines(file).count(String::isNotBlank)

    private fun reasoning(id: String, encrypted: String): JsonElement =
        Json.parseToJsonElement("""{"type":"reasoning","id":"$id","summary":[],"encrypted_content":"$encrypted"}""")
}
