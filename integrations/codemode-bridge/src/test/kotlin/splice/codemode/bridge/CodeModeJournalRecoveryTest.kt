// NEW: append recovery never loses a committed cell and can still persist after a torn final delta.
package splice.codemode.bridge

import com.sun.management.ThreadMXBean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.CodeModeUpstreamLedger
import splice.codemode.bridge.history.durable.CodeModeHistoryStorage
import splice.codemode.bridge.state.CodeModeStateDelta
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.CodeModeStateText
import splice.codemode.bridge.state.save.CodeModeStateWrite
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Tear
import splice.core.memory.HeapBudget
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime

private const val BLOATED_BYTES = 9L * 1024 * 1024
private const val MAX_COMPACTED_BYTES = 64L * 1024
private const val UPDATED_AT = 1_790_000_000_000L

// why: twice the child JVM's whole heap, so a loader that reads the file into memory cannot finish.
private const val LARGER_THAN_HEAP_BYTES = 64L * 1024 * 1024
private const val CHILD_HEAP = "-Xmx32m"

// why: one large cell, as a long tool result re-appended at each step makes one.
private const val DELTA_OUTPUT_CHARS = 64 * 1024

/** The streaming test's child JVM: reads one journal and prints how many cells it holds. */
internal object JournalReadProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        println(CodeModeStateJournal.read(Path.of(args[0]), Json).records.size)
    }
}

class CodeModeConversationIdentityTest {
    private val codec = Json { encodeDefaults = true }

    @TempDir
    lateinit var dir: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `conversation identity alone is durable through both store save paths`(changedCell: Boolean) {
        val record = CodeModeRecords.of("synthetic", 1)
        val store = store().also { it.load() }
        store.save(listOf(record), emptyList())
        val before = record.snapshot()
        record.update { copy(conversationId = "synthetic-conversation") }
        assertFalse(CodeModeStateJournal.same(before, record.snapshot()))
        if (changedCell) {
            store.save(listOf(record), emptyList(), dirtyKeys = setOf(record.key), changedRecord = record)
        } else {
            store.save(listOf(record), emptyList())
        }
        val restored = store().load().records.single()
        assertEquals(record.conversationId, restored.conversationId)
        assertEquals(record.conversationId, restored.restore().conversationId)
    }

    @Test
    fun `newer legacy sibling with changed conversation identity wins over journal extension preference`() {
        val record = CodeModeRecords.of("synthetic", 1)
        store().also { it.load() }.save(listOf(record), emptyList())
        val journal = Files.list(location().dir).use { it.toList().single() }
        val legacy = journal.resolveSibling(journal.fileName.toString().removeSuffix("l"))
        val newer = record.snapshot().copy(conversationId = "synthetic-new-conversation")
        Files.writeString(legacy, codec.encodeToString(CodeModePersistedState(records = listOf(newer))))
        Files.setLastModifiedTime(journal, FileTime.fromMillis(1_000))
        Files.setLastModifiedTime(legacy, FileTime.fromMillis(2_000))
        assertEquals(newer.conversationId, store().load().records.single().conversationId)
    }

    private fun location() = CodeModeStateLocation(dir.resolve("state"), dir.resolve("legacy.json"))

    private fun store() = CodexCodeModeStore(location(), codec, {})
}

class CodeModeJournalRecoveryTest {
    private val pretty = Json { prettyPrint = true }
    private val codec = Json { encodeDefaults = true }

    @TempDir
    lateinit var dir: Path

    @Test
    fun `a source-only save neither rewrites nor reencodes a large root history`(reporter: TestReporter) {
        val root = CodeModeRecords.of("alpha", 1).apply {
            update {
                val next = listOf(CodeModeNativeSegment(0, listOf(JsonPrimitive("x".repeat(1024 * 1024)))))
                copy(carry = carry.copy(segments = next))
            }
        }
        val store = store().also { it.load() }
        store.save(listOf(root), emptyList())
        val file = Files.list(location().dir).use { it.toList().single { path -> path.toString().endsWith(".jsonl") } }
        // Warm the append implementation and coverage instrumentation, not the measured source change.
        root.update { copy(progress = progress.copy(output = "warm append")) }
        store.save(listOf(root), emptyList(), dirtyKeys = setOf(root.key), changedRecord = root)
        root.update { copy(progress = progress.copy(output = null)) }
        store.save(listOf(root), emptyList(), dirtyKeys = setOf(root.key), changedRecord = root)
        val beforeBytes = Files.size(file)
        val bean = checkNotNull(ManagementFactory.getThreadMXBean() as? ThreadMXBean)
        bean.isThreadAllocatedMemoryEnabled = true
        val thread = Thread.currentThread().threadId()
        root.update { copy(origin = origin.copy(source = origin.source + "; next source fragment")) }
        val beforeAllocated = bean.getThreadAllocatedBytes(thread)
        store.save(listOf(root), emptyList(), dirtyKeys = setOf(root.key), changedRecord = root)
        val allocated = bean.getThreadAllocatedBytes(thread) - beforeAllocated
        val written = Files.size(file) - beforeBytes
        val measured = mapOf("sourceSaveBytes" to written.toString(), "sourceSaveAllocated" to allocated.toString())
        reporter.publishEntry(measured)
        val receipt = Path.of("build/reports/source-save-cost.json")
        Files.createDirectories(receipt.parent)
        Files.writeString(receipt, "{\"bytesWritten\":$written,\"bytesAllocated\":$allocated}\n")
        assertTrue(written < 32 * 1024, "source-only save wrote $written bytes and allocated $allocated bytes")
        assertTrue(allocated < 512 * 1024, "source-only save allocated $allocated bytes for a 1 MiB unchanged history")
        val restored = CodeModeStateJournal.read(file, Json).records.single()
        assertEquals(root.origin.source, restored.source)
        assertEquals(root.carry.segments, restored.nativeSegments)
    }

    @Test
    fun `a legacy formatted checkpoint accepts new cell deltas`() {
        val file = dir.resolve("journal.json")
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        Files.writeString(file, pretty.encodeToString(CodeModePersistedState(records = listOf(record))))
        val updated = record.copy(output = "new")
        val delta = CodeModeStateDelta("alpha", listOf(updated), emptySet(), emptyList())
        CodeModeStateJournal.write(file, Json.encodeToString(delta))
        assertEquals("new", CodeModeStateJournal.read(file, Json).records.single().output)
    }

    @Test
    fun `a torn final delta leaves earlier durable state readable and a retry can append`() {
        val file = dir.resolve("journal.json")
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        val checkpoint = CodeModePersistedState(records = listOf(record))
        CodeModeStateJournal.write(file, Json.encodeToString(checkpoint))
        Files.writeString(file, """{"key":"alpha","records":[""", StandardOpenOption.APPEND)
        assertEquals(record.id, CodeModeStateJournal.read(file, Json).records.single().id)

        val updated = record.copy(output = "after recovery")
        val delta = CodeModeStateDelta("alpha", listOf(updated), emptySet(), emptyList())
        CodeModeStateJournal.write(file, Json.encodeToString(delta))
        assertEquals("after recovery", CodeModeStateJournal.read(file, Json).records.single().output)
    }

    @Test
    fun `every prefix of a torn first delta keeps the committed checkpoint`() {
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        val checkpoint = CodeModePersistedState(records = listOf(record))
        val delta = Json.encodeToString(
            CodeModeStateDelta("alpha", listOf(record.copy(output = "new")), emptySet(), emptyList()),
        )
        listOf(Json.encodeToString(checkpoint), pretty.encodeToString(checkpoint)).forEachIndexed { layout, text ->
            delta.indices.drop(1).forEach { prefix ->
                val file = dir.resolve("tear-$layout-$prefix.json")
                CodeModeStateJournal.write(file, text)
                Files.writeString(file, delta.take(prefix), StandardOpenOption.APPEND)
                assertEquals(record.id, CodeModeStateJournal.read(file, Json).records.single().id, "prefix $prefix")
                CodeModeStateJournal.write(file, delta)
                assertEquals("new", CodeModeStateJournal.read(file, Json).records.single().output, "retry $prefix")
            }
        }
    }

    /** A full disk or a kill can cut a write inside a multi-byte character. The torn tail is dropped and
     *  the journal still loads; a strict decoder threw and the next save overwrote every cell. */
    @Test
    fun `a delta torn inside a multi-byte character keeps the committed checkpoint`() {
        val file = dir.resolve("torn-utf8.json")
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        CodeModeStateJournal.write(file, Json.encodeToString(CodeModePersistedState(records = listOf(record))))
        val delta = Json.encodeToString(
            CodeModeStateDelta("alpha", listOf(record.copy(output = "café")), emptySet(), emptyList()),
        ).encodeToByteArray()
        val tear = delta.indexOfFirst { it == 0xC3.toByte() } + 1
        Files.write(file, delta.copyOf(tear), StandardOpenOption.APPEND)
        assertEquals(record.id, CodeModeStateJournal.read(file, Json).records.single().id)
    }

    @Test
    fun `an uncommitted tail never hides a corrupt committed entry`() {
        val file = dir.resolve("corrupt.json")
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        CodeModeStateJournal.write(file, Json.encodeToString(CodeModePersistedState(records = listOf(record))))
        CodeModeStateJournal.write(
            file,
            Json.encodeToString(CodeModeStateDelta("alpha", listOf(record), emptySet(), emptyList())),
        )
        Files.writeString(file, "{\"key\":invalid}\n{", StandardOpenOption.APPEND)
        assertThrows<IllegalArgumentException> { CodeModeStateJournal.read(file, Json) }
    }

    @Test
    fun `a delta cannot become a checkpoint when the conversation file disappeared`() {
        val file = dir.resolve("missing.json")
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        val delta = CodeModeStateDelta("alpha", listOf(record), emptySet(), emptyList())
        assertThrows<IOException> { CodeModeStateJournal.write(file, Json.encodeToString(delta)) }
        assertFalse(Files.exists(file), "a retry must recreate the whole committed checkpoint first")
    }

    /** Oct 1: each step re-appended its whole cell and only a removal compacted, so one conversation's
     *  journal reached 2 GB over 4 MB of live cells and a 2 GB daemon died reading it at boot. Each case
     *  holds two cells and an expiry marker, so a compaction that drops either fails. */
    @Test
    fun `a journal far past its live cells is compacted when it loads`() {
        val (_, file) = bloatedConversation()
        store().load()
        assertCompacted(file, listOf(null, "kept"))
    }

    @Test
    fun `a cell write compacts a journal that outgrew its cells while the head ran`() {
        val (store, file) = bloatedConversation()
        first.update { copy(progress = progress.copy(output = "again")) }
        store.save(listOf(first, second), listOf(marker), dirtyKeys = setOf("alpha"), changedRecord = first)
        assertCompacted(file, listOf("again", "kept"))
    }

    @Test
    fun `a whole conversation save compacts a journal that outgrew its cells while the head ran`() {
        val (store, file) = bloatedConversation()
        first.update { copy(progress = progress.copy(output = "whole")) }
        store.save(listOf(first, second), listOf(marker))
        assertCompacted(file, listOf("whole", "kept"))
    }

    /** A client may send an unpaired surrogate in a tool result. An append writes it as `?`; a
     *  compaction must too, or every later save of an outgrown conversation fails. */
    @Test
    fun `an outgrown journal holding an unpaired surrogate compacts as an append writes it`() {
        val (store, file) = bloatedConversation()
        first.update { copy(progress = progress.copy(output = "ok" + Char(0xD83D))) }
        store.save(listOf(first, second), listOf(marker), dirtyKeys = setOf("alpha"), changedRecord = first)
        assertCompacted(file, listOf("ok?", "kept"))
    }

    /** A compaction that cannot be written at load leaves the journal as it was and still loads its
     *  cells; dropping the conversation there would let its next save overwrite it. */
    @Test
    fun `a compaction that fails at load keeps the conversation and its journal`() {
        val (_, file) = bloatedConversation()
        val before = Files.readAllBytes(file)
        val refusing = CodeModeStateWrite { path, text ->
            if (text.startsWith("{\"key\":")) CodeModeStateJournal.write(path, text) else throw IOException("refused")
        }
        val loaded = CodexCodeModeStore(location(), Json { encodeDefaults = true }, {}, writer = refusing).load()
        assertEquals(listOf(first.id, second.id), loaded.records.map { it.id })
        assertEquals(listOf(null, "kept"), loaded.records.map { it.output })
        assertEquals(listOf(marker), loaded.expired)
        assertTrue(before.contentEquals(Files.readAllBytes(file)), "a compaction that failed changed the journal")
    }

    /** Loading streams the journal a line at a time: a journal twice the size of a child JVM's whole
     *  heap loads there, where reading the file into memory cannot. */
    @Test
    @Timeout(120)
    fun `a journal larger than the whole heap loads a line at a time`() {
        val file = dir.resolve("larger-than-heap.json")
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        CodeModeStateJournal.write(file, Json.encodeToString(CodeModePersistedState(records = listOf(record))))
        val cell = record.copy(output = "x".repeat(DELTA_OUTPUT_CHARS))
        val delta = Json.encodeToString(CodeModeStateDelta("alpha", listOf(cell), emptySet(), emptyList())) + "\n"
        Files.newBufferedWriter(file, StandardOpenOption.APPEND).use { out ->
            repeat((LARGER_THAN_HEAP_BYTES / delta.length).toInt() + 1) { out.write(delta) }
        }
        val classpath = checkNotNull(System.getProperty("codex.testClasspath"))
        val java = "${System.getProperty("java.home")}/bin/java"
        val child = ProcessBuilder(
            java,
            CHILD_HEAP,
            "-cp",
            classpath,
            JournalReadProbe::class.java.name,
            file.toString(),
        ).redirectErrorStream(true).start()
        val output = child.inputStream.bufferedReader().readText()
        assertEquals(0, child.waitFor(), output)
        assertEquals("1", output.trim())
    }

    /** Every serialized field except immutable cell and conversation identities earns a replacement. */
    private fun populated(base: CodeModeRecordSnapshot): CodeModeRecordSnapshot {
        val fields = codec.encodeToJsonElement(base).jsonObject
        val values = codec.parseToJsonElement(
            """
            {
              "outer":{"synthetic":"payload"},"outerCallId":"changed-call","source":"changed source",
              "phase":"COMPLETED","pending":[{"runtimeId":"r","clientId":"c","name":"Read",
              "arguments":{"synthetic":true},"exposed":true}],
              "results":{"r":{"output":"synthetic result","isError":true,"media":["synthetic media"]}},
              "output":"synthetic output","completionError":"synthetic completion error",
              "error":"synthetic error","totalCalls":71,"rounds":72,
              "updatedAt":73,"lastDigest":"changed digest","baselineInputCount":74,
              "baselineInputDigest":"changed input","metadataVersion":75,"baselineLogicalCount":76,
              "baselineLogicalDigest":"changed logical","nativeSegments":[{"logicalOffset":77,"items":["native"]}],
              "continuity":["logical"],"continuityReplay":[{"logicalOffset":78,"items":["replay"]}],
              "nativeAfterExec":[{"type":"reasoning","id":"after-exec-reason","status":"completed",
              "encrypted_content":"synthetic-after","summary":[],"content":[]},
              {"type":"message","id":"after-exec-message","status":"completed","role":"assistant",
              "phase":"commentary","content":[{"type":"output_text","text":"after exec prose","annotations":[]}]}],
              "issued":[{"requestDigest":"issued digest","calls":[]}],"sessionId":"synthetic session",
              "conversationId":"synthetic conversation","nativeBaseId":"synthetic parent","replayAnchors":{"baseline":{"itemDigest":"anchor","occurrence":79},
              "native":{}},"sourceState":{"complete":true,"consumed":true},
              "postedOn":80,"nativeCellId":"synthetic cell","nativeCompleted":true,"dispatchStarted":true,
              "nativeBatch":{"ownerId":"synthetic owner","ordinal":81,"dispatched":false,"size":82,"settled":true,
              "items":[{"type":"message"}]},
              "deliveredOnly":[{"type":"message"}],"nativeOutput":{"type":"reasoning"},
              "nativeNotifications":[{"type":"notification"}],
              "revision":83,"dispatch":{"effectId":"synthetic-effect","stage":"unknown"}
            }
            """.trimIndent(),
        ).jsonObject
        assertEquals(fields.keys - setOf("id", "key"), values.keys, "fixture covers the serializer's field denominator")
        assertTrue(values.all { (name, value) -> fields[name] != value }, "each fixture field must actually differ")
        return codec.decodeFromJsonElement(JsonObject(fields + values))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `patches replace every serialized field including defaults empty collections and nullable body state`(
        knownEmptyTail: Boolean,
    ) {
        val file = dir.resolve("all-fields.json")
        val empty = CodeModeRecords.of("alpha", 1).snapshot().copy(
            nativeAfterExec = if (knownEmptyTail) emptyList() else null,
        )
        val full = populated(empty)
        val prior = CodeModePersistedState(records = listOf(full))
        CodeModeStateJournal.write(file, CodeModeStateJournal.encode("alpha", null, prior, codec))
        val next = CodeModePersistedState(records = listOf(empty))
        val patch = CodeModeStateJournal.encode("alpha", prior, next, codec, file)
        val fields = codec.parseToJsonElement(patch).jsonObject.getValue("patches")
            .jsonArray.single().jsonObject.getValue("fields").jsonObject
        assertEquals(codec.encodeToJsonElement(full).jsonObject.keys - setOf("id", "key"), fields.keys)
        assertEquals(if (knownEmptyTail) JsonArray(emptyList()) else JsonNull, fields["nativeAfterExec"])
        CodeModeStateJournal.write(file, patch)
        assertEquals(codec.encodeToJsonElement(next), codec.encodeToJsonElement(CodeModeStateJournal.read(file, codec)))
        assertEquals(codec.encodeToString(empty).toByteArray(Charsets.UTF_8).size.toLong(), empty.retainedBytes)
    }

    @Test
    fun `older full-cell readers reject patch rows even when unknown fields are ignored`() {
        val prior = CodeModePersistedState(records = listOf(CodeModeRecords.of("alpha", 1).snapshot()))
        val next = CodeModePersistedState(records = listOf(prior.records.single().copy(source = "new source")))
        val patch = CodeModeStateJournal.encode("alpha", prior, next, codec)
        val oldReader = Json { ignoreUnknownKeys = true }
        assertThrows<IllegalArgumentException> {
            assertEquals("alpha", oldReader.decodeFromString<CodeModeStateDelta>(patch).key)
        }
    }

    @Test
    fun `an old full-cell delta can be followed by patches without losing its heavy fields`() {
        val file = dir.resolve("mixed-journal.json")
        val original = populated(CodeModeRecords.of("alpha", 1).snapshot())
        CodeModeStateJournal.write(file, pretty.encodeToString(CodeModePersistedState(records = listOf(original))))
        val old = original.copy(source = "legacy source")
        val delta = CodeModeStateDelta("alpha", listOf(old), emptySet(), emptyList())
        CodeModeStateJournal.write(file, codec.encodeToString(delta))
        val prior = CodeModeStateJournal.read(file, codec)
        CodeModeStateJournal.liveBytes(prior, codec)
        val changed = prior.records.single().copy(source = "patch source")
        val next = CodeModePersistedState(records = listOf(changed))
        CodeModeStateJournal.write(file, CodeModeStateJournal.encode("alpha", prior, next, codec, file))
        assertEquals(codec.encodeToJsonElement(next), codec.encodeToJsonElement(CodeModeStateJournal.read(file, codec)))
    }

    @Test
    fun `every torn patch prefix remains uncommitted and a retry preserves all base fields`() {
        val original = populated(CodeModeRecords.of("alpha", 1).snapshot())
        val prior = CodeModePersistedState(records = listOf(original))
        val checkpoint = CodeModeStateJournal.encode("alpha", null, prior, codec)
        val changed = original.copy(output = "café")
        val next = CodeModePersistedState(records = listOf(changed))
        val patch = CodeModeStateJournal.encode("alpha", prior, next, codec)
        patch.indices.drop(1).forEach { prefix ->
            val file = dir.resolve("patch-tear-$prefix.json")
            CodeModeStateJournal.write(file, checkpoint)
            Files.writeString(file, patch.take(prefix), StandardOpenOption.APPEND)
            val loaded = codec.encodeToJsonElement(CodeModeStateJournal.read(file, codec))
            assertEquals(codec.encodeToJsonElement(prior), loaded)
            CodeModeStateJournal.write(file, patch)
            val retried = codec.encodeToJsonElement(CodeModeStateJournal.read(file, codec))
            assertEquals(codec.encodeToJsonElement(next), retried)
        }
    }

    @Test
    fun `a patch torn inside UTF-8 keeps its base and retry commits the complete field`() {
        val file = dir.resolve("patch-utf8.json")
        val original = CodeModeRecords.of("alpha", 1).snapshot()
        val prior = CodeModePersistedState(records = listOf(original))
        CodeModeStateJournal.write(file, CodeModeStateJournal.encode("alpha", null, prior, codec))
        val next = CodeModePersistedState(records = listOf(original.copy(output = "café")))
        val patch = CodeModeStateJournal.encode("alpha", prior, next, codec)
        val bytes = patch.toByteArray(Charsets.UTF_8)
        val tear = bytes.indexOfFirst { it == 0xC3.toByte() } + 1
        Files.write(file, bytes.copyOf(tear), StandardOpenOption.APPEND)
        val loaded = codec.encodeToJsonElement(CodeModeStateJournal.read(file, codec))
        assertEquals(codec.encodeToJsonElement(prior), loaded)
        CodeModeStateJournal.write(file, patch)
        assertEquals("café", CodeModeStateJournal.read(file, codec).records.single().output)
    }

    @Test
    fun `legacy insertions need no new fields but only explicit failed boot can reopen their source`() {
        val file = dir.resolve("legacy-insert.json")
        val first = CodeModeRecords.of("alpha", 1).snapshot()
        val checkpoint = codec.encodeToString(CodeModePersistedState(records = listOf(first)))
        val inserted = CodeModeRecords.of("alpha", 2).snapshot().copy(dispatchStarted = true)
        val fields = codec.encodeToJsonElement(inserted).jsonObject
        val legacy = JsonObject(fields - "revision" - "dispatch")
        fun insert(row: JsonObject): CodeModeRecordSnapshot {
            CodeModeStateJournal.write(file, checkpoint)
            val cell = """{"id":"${inserted.id}","fields":$row}"""
            CodeModeStateJournal.write(file, """{"key":"alpha","patches":[$cell],"expired":[]}""")
            return CodeModeStateJournal.read(file, codec).records.last().restore().snapshot()
        }
        assertEquals(CodeModeDispatch(inserted.id, CodeModeDispatchStage.UNKNOWN), insert(legacy).dispatch)
        val unstarted = insert(JsonObject(legacy + ("phase" to JsonPrimitive("STARTING"))))
        assertEquals(CodeModeDispatch(inserted.id, CodeModeDispatchStage.PREPARED), unstarted.dispatch)
        assertThrows<IllegalArgumentException> { insert(JsonObject(fields - "dispatch")) }
        assertThrows<IllegalArgumentException> { insert(JsonObject(fields - "revision")) }
    }

    @Test
    fun `a new patch cell missing only defaulted source state has no complete base`() {
        val original = CodeModeRecords.of("alpha", 1).snapshot()
        val inserted = CodeModeRecords.of("alpha", 2).snapshot()
        val fields = JsonObject(codec.encodeToJsonElement(inserted).jsonObject - "sourceState")
        // The serializer accepts this row; only the patch completeness boundary can reject it.
        assertEquals(inserted.id, codec.decodeFromJsonElement<CodeModeRecordSnapshot>(fields).id)
        val file = dir.resolve("default-insertion.json")
        CodeModeStateJournal.write(file, codec.encodeToString(CodeModePersistedState(records = listOf(original))))
        val cell = """{"id":"${inserted.id}","fields":$fields}"""
        CodeModeStateJournal.write(file, """{"key":"alpha","patches":[$cell],"expired":[]}""")
        val failure = assertThrows<IllegalArgumentException> { CodeModeStateJournal.read(file, codec) }
        assertEquals("code-mode journal patch has no complete base cell", failure.message)
    }

    @Test
    fun `new patch cells require all descriptor fields and identity changes fail loudly`() {
        val original = CodeModeRecords.of("alpha", 1).snapshot()
        val next = CodeModeRecords.of("alpha", 2).snapshot()
        val file = dir.resolve("insert.json")
        val prior = CodeModePersistedState(records = listOf(original))
        val checkpoint = CodeModeStateJournal.encode("alpha", null, prior, codec)
        CodeModeStateJournal.write(file, checkpoint)
        val state = CodeModePersistedState(records = listOf(original, next))
        val patch = CodeModeStateJournal.encode("alpha", prior, state, codec, file)
        CodeModeStateJournal.write(file, patch)
        val loaded = codec.encodeToJsonElement(CodeModeStateJournal.read(file, codec))
        assertEquals(codec.encodeToJsonElement(state), loaded)
        listOf(
            """{"id":"${next.id}","fields":{"id":"${next.id}","key":"alpha","source":"truncated"}}""",
            """{"id":"${original.id}","fields":{"id":"other"}}""",
            """{"id":"${original.id}","fields":{"key":"other"}}""",
        ).forEach { cell ->
            CodeModeStateJournal.write(file, checkpoint)
            CodeModeStateJournal.write(file, """{"key":"alpha","patches":[$cell],"expired":[]}""")
            assertThrows<IllegalArgumentException> { CodeModeStateJournal.read(file, codec) }
        }
    }

    @Test
    fun `changed-cell recovery recreates a missing file with every live cell and expiry marker`() {
        val store = store().also { it.load() }
        store.save(listOf(first, second), listOf(marker))
        val file = Files.list(location().dir).use { it.toList().single() }
        Files.delete(file)
        first.update { copy(origin = origin.copy(source = "recovered source")) }
        store.save(listOf(first, second), listOf(marker), dirtyKeys = setOf("alpha"), changedRecord = first)
        val recovered = CodeModeStateJournal.read(file, codec)
        assertEquals(listOf(first.id, second.id), recovered.records.map { it.id })
        assertEquals(listOf(first.progress.output, second.progress.output), recovered.records.map { it.output })
        assertEquals(listOf(marker), recovered.expired)
    }

    @Test
    fun `retained byte accounting matches actual UTF-8 for every character width and malformed surrogates`() {
        listOf("ascii", "café", "你好", "😀", "a\uD83Db", "\uDC00").forEach { text ->
            assertEquals(text.toByteArray(Charsets.UTF_8).size.toLong(), CodeModeStateText(text).bytes)
            val record = CodeModeRecords.of("alpha", 1).snapshot().copy(output = text)
            CodeModeStateJournal.liveBytes(CodeModePersistedState(records = listOf(record)), codec)
            assertEquals(codec.encodeToString(record).toByteArray(Charsets.UTF_8).size.toLong(), record.retainedBytes)
        }
    }

    private val first = CodeModeRecords.of("alpha", 1, UPDATED_AT)
    private val second = CodeModeRecords.of("alpha", 2, UPDATED_AT + 1).apply {
        update { copy(progress = progress.copy(output = "kept")) }
    }
    private val marker = CodeModeExpiredSnapshot("alpha", "digest-gone", setOf("gone-result"), UPDATED_AT - 1)

    /** A store holding [first], [second] and [marker], whose journal then re-appends [first]'s cell until
     *  it passes the compaction floor, as each step of a long conversation did before compaction. */
    private fun bloatedConversation(): Pair<CodexCodeModeStore, Path> {
        val store = store().also { it.load() }
        store.save(listOf(first, second), listOf(marker))
        val file = Files.list(location().dir).use { files ->
            files.toList().single { it.fileName.toString().endsWith(".jsonl") }
        }
        val cell = CodeModeStateJournal.read(file, Json).records.first()
        val delta = Json.encodeToString(CodeModeStateDelta("alpha", listOf(cell), emptySet(), listOf(marker))) + "\n"
        Files.writeString(file, delta.repeat((BLOATED_BYTES / delta.length).toInt() + 1), StandardOpenOption.APPEND)
        assertTrue(Files.size(file) > BLOATED_BYTES)
        return store to file
    }

    /** [file] is a small checkpoint holding both cells, with these outputs in order, and the marker. */
    private fun assertCompacted(file: Path, outputs: List<String?>) {
        assertTrue(Files.size(file) < MAX_COMPACTED_BYTES, "the journal stayed ${Files.size(file)} bytes")
        val state = CodeModeStateJournal.read(file, Json)
        assertEquals(listOf(first.id, second.id), state.records.map { it.id })
        assertEquals(outputs, state.records.map { it.output })
        assertEquals(listOf(marker), state.expired)
    }

    private fun location() = CodeModeStateLocation(dir.resolve("state"), dir.resolve("legacy.json"))

    private fun store() = CodexCodeModeStore(location(), Json { encodeDefaults = true }, {})

    @Test
    fun `committed deletion purges prior payload bytes and does not resurrect its cell`() {
        val file = dir.resolve("journal.json")
        val first = CodeModeRecords.of("alpha", 1).snapshot().copy(output = "private-expired-payload")
        val second = CodeModeRecords.of("alpha", 2).snapshot()
        val checkpoint = CodeModePersistedState(records = listOf(first, second))
        CodeModeStateJournal.write(file, Json.encodeToString(checkpoint))
        val next = CodeModePersistedState(records = listOf(second))
        CodeModeStateJournal.write(file, CodeModeStateJournal.encode("alpha", checkpoint, next, Json))
        assertEquals(listOf(second.id), CodeModeStateJournal.read(file, Json).records.map { it.id })
        assertFalse(Files.readString(file).contains("private-expired-payload"))
    }
}

class CodeModeJournalValidationTest(@param:TempDir private val dir: Path) {
    private val codec = Json { encodeDefaults = true }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `committed invalid fields cannot be repaired by later patches`(inserting: Boolean) {
        val file = dir.resolve("superseded.jsonl")
        val first = CodeModeRecords.of("alpha", 1).snapshot()
        val target = if (inserting) CodeModeRecords.of("alpha", 2).snapshot() else first
        val checkpoint = codec.encodeToString(CodeModePersistedState(records = listOf(first)))
        val full = codec.encodeToJsonElement(target).jsonObject
        val base = if (inserting) full else emptyMap()
        fun patch(fields: JsonObject): String =
            """{"key":"alpha","patches":[{"id":"${target.id}","fields":$fields}],"expired":[]}"""

        val invalid = mapOf(
            "phase" to JsonPrimitive("INVALID"),
            "sourceState" to JsonObject(mapOf("complete" to JsonArray(emptyList()))),
            "replayAnchors" to JsonObject(emptyMap()),
        )
        invalid.forEach { (name, bad) ->
            val broken = patch(JsonObject(base + (name to bad)))
            Files.writeString(file, "$checkpoint\n$broken\n${patch(full)}\n")
            assertThrows<IllegalArgumentException> { CodeModeStateJournal.read(file, codec) }
        }
    }

    @Test
    fun `patches can add and clear optional payloads in a journal larger than the restore budget`() {
        val file = dir.resolve("bounded-patches.jsonl")
        val cell = CodeModeRecords.of("alpha", 1).snapshot().copy(sessionId = "kept")
        val state = CodeModePersistedState(records = listOf(cell))
        val payload = JsonArray(listOf(JsonPrimitive("x".repeat(8 * 1024))))
        fun patch(value: JsonArray): String {
            val changed = """{"id":"${cell.id}","fields":{"nativeNotifications":$value}}"""
            return """{"key":"alpha","patches":[$changed],"expired":[]}"""
        }

        Files.newBufferedWriter(file).use { writer ->
            // The sparse checkpoint has no nativeNotifications entry until the first patch adds it.
            writer.appendLine(Json.encodeToString(state))
            val grow = patch(payload)
            val clear = patch(JsonArray(emptyList()))
            repeat(100) {
                writer.appendLine(grow)
                writer.appendLine(clear)
            }
            writer.appendLine(grow)
        }
        val heap = HeapBudget(Long.MAX_VALUE, 512 * 1024)
        assertTrue(Files.size(file) > heap.limitBytes)
        val loaded = CodeModeStateJournal.read(file, codec, heap)
        val expected = codec.encodeToJsonElement(
            state.copy(records = listOf(cell.copy(nativeNotifications = payload))),
        )
        assertEquals(expected, codec.encodeToJsonElement(loaded))
    }

    @Test
    fun `unknown fields in a patch follow the journal codec`() {
        val file = dir.resolve("unknown-field.jsonl")
        val record = CodeModeRecords.of("alpha", 1).snapshot()
        val checkpoint = codec.encodeToString(CodeModePersistedState(records = listOf(record)))
        val cell = """{"id":"${record.id}","fields":{"future":1,"postedOn":100}}"""
        val patch = """{"key":"alpha","patches":[$cell],"expired":[]}"""
        val replacement = CodeModeStateDelta("alpha", listOf(record), emptySet(), emptyList())
        Files.writeString(file, "$checkpoint\n$patch\n${codec.encodeToString(replacement)}\n")
        assertThrows<IllegalArgumentException> { CodeModeStateJournal.read(file, codec) }
        Files.writeString(file, "$checkpoint\n$patch\n")
        val tolerant = Json(codec) { ignoreUnknownKeys = true }
        assertEquals(100L, CodeModeStateJournal.read(file, tolerant).records.single().postedOn)
    }
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
class CodeModeJournalIsolationTest {
    private val codec = Json { encodeDefaults = true }

    @TempDir
    lateinit var dir: Path

    private data class Conversation(
        val store: CodexCodeModeStore,
        val location: CodeModeStateLocation,
        val records: List<splice.codemode.bridge.CodeModeRecord>,
        val file: Path,
        val healthy: Path,
    )

    @Test
    fun `a corrupt committed checkpoint cannot abort recovery of another conversation`() {
        corruptCells().forEachIndexed { index, cell ->
            val fixture = corruptConversation(index, cell)
            val recovered = CodexCodeModeStore(fixture.location, codec, {}).load()
            assertEquals(listOf(fixture.records.last().id), recovered.records.map { it.id }, "corrupt base $index")
            assertFalse(Files.exists(fixture.file), "only the malformed conversation is dropped")
            assertTrue(Files.exists(fixture.healthy))
        }
    }

    @Test
    fun `a live append over corrupt committed state and a torn tail fails only that conversation`() {
        corruptCells().forEachIndexed { index, cell ->
            val fixture = corruptConversation(index, cell)
            Files.writeString(fixture.file, """{"key":""", StandardOpenOption.APPEND)
            val before = Files.readString(fixture.file)
            val first = fixture.records.first().apply {
                update { copy(progress = progress.copy(output = "new alpha output")) }
            }
            val failure = assertThrows<CodeModePersistenceException> {
                fixture.store.save(fixture.records, emptyList(), dirtyKeys = setOf(first.key), changedRecord = first)
            }
            assertTrue(failure.cause is IOException)
            assertTrue(failure.cause?.cause is IllegalArgumentException)
            assertEquals("code-mode journal has corrupt committed state", failure.cause?.message)
            assertEquals(before, Files.readString(fixture.file), "corrupt committed bytes must not be appended")
            assertEquals(setOf(first.key), fixture.store.pendingKeys)
            val second = fixture.records.last().apply {
                update { copy(progress = progress.copy(output = "healthy beta output")) }
            }
            fixture.store.save(fixture.records, emptyList(), dirtyKeys = setOf(second.key), changedRecord = second)
            val stored = CodeModeStateJournal.read(fixture.healthy, codec).records.single()
            assertEquals(second.progress.output, stored.output)
            // The failed append marks only alpha uncertain; its explicit retry replaces the complete state.
            fixture.store.save(fixture.records, emptyList(), dirtyKeys = setOf(first.key), changedRecord = first)
            assertTrue(fixture.store.pendingKeys.isEmpty())
            val recovered = CodexCodeModeStore(fixture.location, codec, {}).load()
            assertEquals(
                fixture.records.map { it.progress.output }.toSet(),
                recovered.records.map { it.output }.toSet(),
            )
        }
    }

    @Test
    fun `a committed patch or delta omitting expired is isolated as decode corruption at load`() {
        incompleteEntries().forEachIndexed { index, entry ->
            val complete = codec.encodeToJsonElement(CodeModeRecords.of("alpha", 1).snapshot()).jsonObject
            val fixture = corruptConversation(index, complete)
            Files.writeString(fixture.file, entry + "\n", StandardOpenOption.APPEND)
            assertThrows<MissingFieldException> { CodeModeStateJournal.read(fixture.file, codec) }
            val recovered = CodexCodeModeStore(fixture.location, codec, {}).load()
            assertEquals(listOf(fixture.records.last().id), recovered.records.map { it.id })
            assertFalse(Files.exists(fixture.file))
        }
    }

    @Test
    fun `a live torn tail over a committed entry omitting expired is a typed persistence failure`() {
        incompleteEntries().forEachIndexed { index, entry ->
            val complete = codec.encodeToJsonElement(CodeModeRecords.of("alpha", 1).snapshot()).jsonObject
            val fixture = corruptConversation(index, complete)
            Files.writeString(fixture.file, entry + "\n" + """{"key":""", StandardOpenOption.APPEND)
            val before = Files.readString(fixture.file)
            val first = fixture.records.first().apply {
                update { copy(progress = progress.copy(output = "new alpha output")) }
            }
            val failure = assertThrows<CodeModePersistenceException> {
                fixture.store.save(fixture.records, emptyList(), dirtyKeys = setOf(first.key), changedRecord = first)
            }
            assertTrue(failure.cause?.cause is MissingFieldException)
            assertEquals(before, Files.readString(fixture.file))
            val healthy = CodeModeStateJournal.read(fixture.healthy, codec)
            assertEquals(fixture.records.last().id, healthy.records.single().id)
        }
    }

    @Test
    fun `the actual append force is observable separately from checkpoint directory force`() {
        val file = dir.resolve("observed-force.jsonl")
        val original = CodeModeRecords.of("alpha", 1).snapshot()
        val prior = CodeModePersistedState(records = listOf(original))
        CodeModeStateJournal.write(file, codec.encodeToString(prior))
        val next = CodeModePersistedState(records = listOf(original.copy(output = "changed")))
        var forces = 0
        CodeModeStateJournal.write(file, CodeModeStateJournal.encode("alpha", prior, next, codec)) { target, channel ->
            assertEquals(file, target)
            forces++
            channel.force(true)
        }
        assertEquals(1, forces, "one actual file force, not one counted journal line")
        assertEquals("changed", CodeModeStateJournal.read(file, codec).records.single().output)
    }

    private fun incompleteEntries(): List<String> = listOf(
        """{"key":"alpha","patches":[]}""",
        """{"key":"alpha","records":[],"removed":[]}""",
    )

    private fun corruptCells(): List<JsonObject?> {
        val complete = codec.encodeToJsonElement(CodeModeRecords.of("alpha", 1).snapshot()).jsonObject
        return listOf(JsonObject(complete - "id"), JsonObject(complete + ("id" to JsonNull)), null)
    }

    private fun corruptConversation(index: Int, cell: JsonObject?): Conversation {
        val records = listOf(CodeModeRecords.of("alpha", 1), CodeModeRecords.of("beta", 1))
        val location = CodeModeStateLocation(dir.resolve("corrupt-$index"), dir.resolve("legacy-$index.json"))
        val store = CodexCodeModeStore(location, codec, {}).also { it.load() }
        store.save(records, emptyList())
        val files = Files.list(location.dir).use { paths ->
            paths.toList().associateBy { CodeModeStateJournal.read(it, codec).records.single().key }
        }
        val checkpoint = JsonObject(
            mapOf(
                "version" to JsonPrimitive(1),
                "records" to JsonArray(cell?.let { listOf(it) }.orEmpty()),
                "expired" to JsonArray(emptyList()),
            ),
        )
        val file = files.getValue("alpha")
        Files.writeString(
            file,
            checkpoint.toString() + "\n" + """{"key":"alpha","patches":[],"expired":[]}""" + "\n",
        )
        return Conversation(store, location, records, file, files.getValue("beta"))
    }
}

class CodeModeLiveSwitchPartialAndInterruptTest : CodeModeBridgeTestSupport() {
    private val codec = Json { encodeDefaults = true }

    @Test
    fun `live-switching journaling off and back on flushes dirty records and behind-memory history`() {
        var on = true
        val location = CodeModeStateLocation(
            stateLocation().dir,
            stateLocation().legacyFile,
            CodeModeJournaling { on },
        )
        val store = CodexCodeModeStore(location, codec, {}).also { it.load() }
        val record = CodeModeRecords.of("alpha", 1)
        store.save(listOf(record), emptyList())
        val recordFile = store.files.path("alpha")
        val beforeRecord = Files.readAllBytes(recordFile)

        val history = CodeModeUpstreamLedger(storage = CodeModeHistoryStorage(location, codec, 4L * 1024 * 1024))
        val firstPost = listOf(JsonPrimitive("post-1"))
        val firstId = history.record("alpha", CodeModeLedgerEntry(firstPost, firstPost, emptyList()))
        val historyFile = location.dir.resolve("history")
            .resolve(splice.core.perf.InputDigest.hex("alpha") + ".jsonl")
        val beforeHistory = Files.readAllBytes(historyFile)

        on = false
        record.update { copy(progress = progress.copy(output = "edited-while-off")) }
        store.save(listOf(record), emptyList(), dirtyKeys = setOf("alpha"), changedRecord = record)
        val secondPost = listOf(JsonPrimitive("post-1"), JsonPrimitive("post-2"))
        history.record("alpha", CodeModeLedgerEntry(secondPost, secondPost, emptyList()), baseId = firstId)
        assertArrayEquals(beforeRecord, Files.readAllBytes(recordFile), "record disk unchanged while journaling off")
        assertArrayEquals(beforeHistory, Files.readAllBytes(historyFile), "history disk unchanged while journaling off")
        assertTrue("alpha" in store.pendingKeys)

        on = true
        store.save(listOf(record), emptyList(), retryOnly = true)
        assertTrue(store.pendingKeys.isEmpty())
        assertEquals("edited-while-off", CodexCodeModeStore(location, codec, {}).load().records.single().output)

        val unrelated = listOf(JsonPrimitive("beta-1"))
        history.record("beta", CodeModeLedgerEntry(unrelated, unrelated, emptyList()))
        val reopened = CodeModeUpstreamLedger(storage = CodeModeHistoryStorage(location, codec, 4L * 1024 * 1024))
        assertEquals(listOf(secondPost, firstPost), reopened.entries("alpha").map { it.sent })
    }

    @Test
    fun `partial-result delivery in sequential mode exposes next call without premature advance`() = runTest {
        val sequentialRuntime = ScriptedRuntime(
            ArrayDeque(
                listOf(
                    CodeModeStep.Calls(listOf(call("first", "Read"), call("second", "Edit"))),
                    CodeModeStep.Completed("seq-done"),
                ),
            ),
        )
        val seqBridge = bridge(sequentialRuntime)
        val seqFirstSink = RecordingSink()
        seqBridge.interceptor(turn(sessionId = "seq"), disableParallel = true)
            .intercept(BASE_REQUEST, seqFirstSink) { RoundResult.Outcome(outerOutcome("outer-seq")) }
        val seqFirstId = seqFirstSink.tools.single().id
        val seqSecondSink = RecordingSink()
        val exposeSecond = seqBridge.interceptor(turn(seqFirstId, "A", "seq"), disableParallel = true)
            .intercept(requestWithResult(seqFirstId, "A"), seqSecondSink) { error("must not post yet") }.turn()
        assertTrue(exposeSecond is TurnOutcome.Success && exposeSecond.hasToolUse)
        assertEquals(1, sequentialRuntime.cell.advances, "first sequential result must only expose second call")
        val seqSecondId = seqSecondSink.tools.single().id
        var seqPosted = ""
        seqBridge.interceptor(
            turn(
                sessionId = "seq",
                results = listOf(CodeModeResult(seqFirstId, "A"), CodeModeResult(seqSecondId, "B")),
            ),
            disableParallel = true,
        ).intercept(requestWithTwoResults(seqFirstId, seqSecondId), RecordingSink()) {
            seqPosted = it
            RoundResult.Outcome(completedOutcome())
        }
        assertEquals(2, sequentialRuntime.cell.advances)
        assertEquals(listOf("A", "B"), sequentialRuntime.cell.results.last().map { it.output })
        assertTrue("seq-done" in seqPosted)
        seqBridge.onHeadStop()
    }

    @Test
    fun `partial-result delivery in parallel mode keeps live cell open until remaining results arrive`() = runTest {
        val parCell = NativeCell(
            "par-cell",
            ArrayDeque(
                listOf(
                    CodeModeStep.Calls(listOf(call("first", "Read"), call("second", "Edit"))),
                    CodeModeStep.WaitingForResults(output = "partial-progress"),
                    CodeModeStep.Completed("par-done"),
                ),
            ),
        )
        val parBridge = bridge(NativeRuntime(ArrayDeque(listOf(parCell))))
        val parSink = RecordingSink()
        parBridge.interceptor(turn(sessionId = "par"), disableParallel = false)
            .intercept(BASE_REQUEST, parSink) { RoundResult.Outcome(outerOutcome("outer-par")) }
        val firstId = parSink.tools.first().id
        val secondId = parSink.tools.last().id
        val waiting = parBridge.interceptor(turn(firstId, "A", "par"), disableParallel = false)
            .intercept(requestWithResult(firstId, "A"), RecordingSink()) { error("must not post while waiting") }
            .turn()
        assertTrue(waiting is TurnOutcome.Failure, waiting.toString())
        assertFalse(parCell.closed, "partial result wait must keep the live cell open")
        var parPosted = ""
        val finished = parBridge.interceptor(
            turn(
                sessionId = "par",
                results = listOf(CodeModeResult(firstId, "A"), CodeModeResult(secondId, "B")),
            ),
            disableParallel = false,
        ).intercept(requestWithTwoResults(firstId, secondId), RecordingSink()) {
            parPosted = it
            RoundResult.Outcome(completedOutcome())
        }.turn()
        assertTrue(finished is TurnOutcome.Success, finished.toString())
        assertEquals(listOf("A", "B"), parCell.submitted.flatten().map { it.output })
        assertTrue("par-done" in parPosted)
        parBridge.onHeadStop()
    }

    @Test
    fun `explicit interrupt stops only active cells of the exact conversation while siblings survive`() = runTest {
        val doneCell = NativeCell("done-cell", ArrayDeque(listOf(CodeModeStep.Completed("done"))))
        val activeOne = NativeCell("active-1", ArrayDeque(listOf(CodeModeStep.Yielded("active-1", "running-1"))))
        val activeTwo = NativeCell("active-2", ArrayDeque(listOf(CodeModeStep.Yielded("active-2", "running-2"))))
        val siblingCell = NativeCell("sibling-1", ArrayDeque(listOf(CodeModeStep.Yielded("sibling-1", "sib"))))
        val afterCell = NativeCell("after-1", ArrayDeque(listOf(CodeModeStep.Completed("after"))))
        val runtime = NativeRuntime(ArrayDeque(listOf(doneCell, activeOne, activeTwo, siblingCell, afterCell)))
        val manager = bridge(runtime)
        val convA = turn(sessionId = "session-a").copy(conversationKey = "conv-a")
        val convB = turn(sessionId = "session-a").copy(conversationKey = "conv-b")

        runExec(manager, convA, "exec-done")
        runExec(manager, convA, "exec-a1")
        runExec(manager, convA, "exec-a2")
        runExec(manager, convB, "exec-sib")

        assertEquals(CodeModeInterruptOutcome.Unavailable, manager.interruptActiveCells("session-b", "conv-a"))
        assertEquals(CodeModeInterruptOutcome.Unavailable, manager.interruptActiveCells("session-a", "missing"))

        val interrupted =
            manager.interruptActiveCells("session-a", "conv-a") as CodeModeInterruptOutcome.Interrupted
        assertEquals(setOf("active-1", "active-2"), interrupted.cells.map { it.cellId }.toSet())
        assertTrue(interrupted.cells.all { it.terminated && it.failure == null })
        assertEquals(0, doneCell.terminateCalls)
        assertEquals(1, activeOne.terminateCalls)
        assertEquals(1, activeTwo.terminateCalls)
        assertEquals(0, siblingCell.terminateCalls)

        val idle = manager.interruptActiveCells("session-a", "conv-a") as CodeModeInterruptOutcome.Interrupted
        assertTrue(idle.cells.isEmpty(), "idle owned conversation must return empty cells list")

        runExec(manager, convA, "exec-after")
        assertEquals(runtime.sessionKeys.first(), runtime.sessionKeys.last(), "native session survives interrupt")
        val siblingEnded =
            manager.interruptActiveCells("session-a", "conv-b") as CodeModeInterruptOutcome.Interrupted
        assertEquals(listOf("sibling-1"), siblingEnded.cells.map { it.cellId })
        manager.onHeadStop()
    }

    @Test
    fun `foreground cancel disconnect and interruption text markers never invoke explicit termination`() = runTest {
        val activeCell = NativeCell("active-cell", ArrayDeque(listOf(CodeModeStep.Yielded("active-cell", "live"))))
        val manager = bridge(NativeRuntime(ArrayDeque(listOf(activeCell))))
        val conv = turn(sessionId = "session-a").copy(conversationKey = "conv-boundary")
        runExec(manager, conv, "exec-live")

        // 1. Foreground coroutine cancellation while an upstream turn is in flight.
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val foreground = async {
            manager.interceptor(conv, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
                entered.complete(Unit)
                gate.await()
                RoundResult.Outcome(completedOutcome())
            }
        }
        entered.await()
        foreground.cancel(CancellationException("foreground HTTP cancel"))
        var cancelled: CancellationException? = null
        try {
            foreground.await()
        } catch (error: CancellationException) {
            cancelled = error
        }
        assertEquals("foreground HTTP cancel", cancelled?.message)
        assertEquals(0, activeCell.terminateCalls, "foreground cancel must not terminate active native cells")

        // 2. Client disconnect (ClientAbandoned) and upstream path tear.
        manager.interceptor(conv, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
            RoundResult.Outcome(TurnOutcome.ClientAbandoned())
        }
        manager.interceptor(conv, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
            RoundResult.Outcome(
                TurnOutcome.Failure(
                    cause = FailureCause.Path.Torn(Tear.RESET, toolOpen = false),
                    at = Position(Moment.MID_CONTENT, streamBegan = true),
                    evidence = FailureEvidence("synthetic disconnect"),
                ),
            )
        }
        assertEquals(0, activeCell.terminateCalls, "disconnects must not terminate active native cells")

        // 3. New user message carrying an interruption text marker.
        val markerRequest = """{"input":[{"role":"developer","content":"s"},""" +
            """{"role":"user","content":"[Request interrupted by user]"}]}"""
        manager.interceptor(conv, disableParallel = false).intercept(markerRequest, RecordingSink()) {
            RoundResult.Outcome(completedOutcome())
        }
        assertEquals(0, activeCell.terminateCalls, "user text markers must not invoke explicit interrupt")

        // 4. Only the explicit control operation terminates the active cell.
        val explicit =
            manager.interruptActiveCells("session-a", "conv-boundary") as CodeModeInterruptOutcome.Interrupted
        assertEquals(listOf(CodeModeInterruptedCell("active-cell", true)), explicit.cells)
        assertEquals(1, activeCell.terminateCalls)
        manager.onHeadStop()
    }

    private suspend fun runExec(manager: CodexCodeModeBridge, conv: CodexCodeModeBridge.Turn, callId: String) {
        val execOutcome = TurnOutcome.Success(
            false,
            false,
            Usage(),
            handoffs = RoundHandoffs(customCalls = listOf(outer(callId))),
        )
        val replies = ArrayDeque(listOf(execOutcome, completedOutcome()))
        manager.interceptor(conv, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
            RoundResult.Outcome(replies.removeFirst())
        }
    }

    private class NativeRuntime(private val cells: ArrayDeque<NativeCell>) : NativeCodeModeLifecycle {
        val sessionKeys = mutableListOf<String>()

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell = error("native lifecycle required")

        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell {
            sessionKeys += sessionKey
            return cells.removeFirst()
        }

        override fun close() = Unit
    }

    private class NativeCell(
        override val cellId: String,
        private val steps: ArrayDeque<CodeModeStep>,
    ) : NativeCodeModeCell {
        val submitted = mutableListOf<List<CodeModeResult>>()
        var terminateCalls = 0
        var closed = false

        override suspend fun submitResults(results: List<CodeModeResult>) {
            submitted += results
        }

        override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = observe(0)

        override suspend fun observe(yieldTimeMs: Long): CodeModeStep = steps.removeFirst()

        override suspend fun terminate(): CodeModeStep {
            terminateCalls++
            closed = true
            return CodeModeStep.Completed("", terminated = true)
        }

        override fun close() {
            closed = true
        }
    }
}
