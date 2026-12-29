package splice.codemode.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.CodeModeUpstreamLedger
import splice.codemode.bridge.history.durable.CodeModeHistoryCheckpoint
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.history.durable.CodeModeHistoryStorage
import splice.core.perf.InputDigest
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.attribute.FileTime

/** A long conversation keeps working past its journal's bound, and its journal survives what happens to it on disk. */
class CodeModeHistoryBoundTest : CodeModeBridgeTestSupport() {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `a conversation keeps taking turns past its journal's bound and its newest history survives a restart`() {
        val ledger = ledger()
        var last = CodeModeLedgerEntry(emptyList(), emptyList(), emptyList())
        repeat(TURNS) { turn ->
            // Each turn shares nothing with the last, as after a compaction, so the journal grows by a whole post.
            val covered = listOf(user("turn-$turn-" + "c".repeat(POST_CHARS)))
            last = CodeModeLedgerEntry(covered, covered + user("sent-$turn"), emptyList())
            ledger.record("long", last)
        }
        assertTrue(Files.size(journal("long")) <= BOUND_BYTES, "the journal outgrew its bound")
        val restored = ledger()
        assertEquals(last.sent, restored.entries("long").first().sent)
        assertEquals(TURNS.toLong(), restored.newest("long"))
        restored.output("long", TURNS.toLong(), listOf(user("answer")), emptyList())
        assertEquals(last.sent + user("answer"), ledger().entries("long").first().sent)
    }

    @Test
    fun `a journal removed under a running head is written whole at its next turn`() {
        val ledger = ledger()
        val first = listOf(user("begin"))
        ledger.record("key", CodeModeLedgerEntry(first, first, emptyList()))
        ledger.record("key", CodeModeLedgerEntry(first + user("two"), first + user("two"), emptyList()))
        Files.delete(journal("key"))
        val third = first + user("two") + user("three")
        ledger.record("key", CodeModeLedgerEntry(third, third, emptyList()))
        val restored = ledger().entries("key")
        assertEquals(third, restored.first().sent)
        assertEquals(3L, restored.first().id)
    }

    @Test
    fun `history kept while journaling was off is written whole once it is back`() {
        var journaling = false
        val location = stateLocation().copy(journaling = CodeModeJournaling { journaling })
        val ledger = CodeModeUpstreamLedger(storage = CodeModeHistoryStorage(location, json, BOUND_BYTES))
        val first = listOf(user("begin"))
        ledger.record("key", CodeModeLedgerEntry(first, first, emptyList()))
        ledger.record("key", CodeModeLedgerEntry(first + user("two"), first + user("two"), emptyList()))
        assertFalse(Files.exists(journal("key")))
        journaling = true
        val third = first + user("two") + user("three")
        ledger.record("key", CodeModeLedgerEntry(third, third, emptyList()))
        assertEquals(third, ledger().entries("key").first().sent)
    }

    @Test
    fun `history kept while journaling was off survives an eviction before its own next turn`() {
        var journaling = false
        val location = stateLocation().copy(journaling = CodeModeJournaling { journaling })
        val ledger = CodeModeUpstreamLedger(capacity = 1, storage = CodeModeHistoryStorage(location, json, BOUND_BYTES))
        val kept = listOf(user("begin"), user("two"))
        ledger.record("quiet", CodeModeLedgerEntry(kept, kept, emptyList()))
        journaling = true
        // Another conversation's turns fill the one-conversation cache past the quiet one.
        repeat(2) { turn ->
            val other = listOf(user("other-$turn"))
            ledger.record("busy", CodeModeLedgerEntry(other, other, emptyList()))
        }
        assertEquals(kept, ledger().entries("quiet").first().sent)

        // The setting comes on right after a post was kept in memory: that post is still written before it can go.
        var reads = 0
        val changing = stateLocation().copy(journaling = CodeModeJournaling { reads++ > 0 })
        val storage = CodeModeHistoryStorage(changing, json, BOUND_BYTES)
        val turning = CodeModeUpstreamLedger(capacity = 1, storage = storage)
        turning.record("turning", CodeModeLedgerEntry(kept, kept, emptyList()))
        val other = listOf(user("another"))
        turning.record("busy", CodeModeLedgerEntry(other, other, emptyList()))
        assertEquals(kept, ledger().entries("turning").first().sent)
    }

    @Test
    fun `a conversation kept only in memory keeps its newest history within the memory budget`() {
        val location = stateLocation().copy(journaling = CodeModeJournaling { false })
        val ledger = CodeModeUpstreamLedger(
            storage = CodeModeHistoryStorage(location, json, BOUND_BYTES),
            cacheBytes = BOUND_BYTES,
        )
        var last = emptyList<JsonElement>()
        val payloads = mutableListOf<WeakReference<JsonElement>>()
        var held = 0
        repeat(TURNS) { turn ->
            last = listOf(user("turn-$turn-" + "m".repeat(POST_CHARS)))
            payloads += WeakReference(last.single())
            ledger.record("memory", CodeModeLedgerEntry(last, last, emptyList()))
            val now = ledger.entries("memory").size
            // Checked on the turn that lets posts go: the next turn's own list would drop what this one still holds.
            if (now <= held) assertTrue(payloads.dropLast(now).all(::collected), "a post let go is still in memory")
            held = now
        }
        val posts = ledger.entries("memory")
        assertEquals(last, posts.first().sent)
        val newest = (TURNS downTo TURNS - posts.size + 1).map(Int::toLong)
        assertEquals(newest, posts.map { it.id }, "the posts kept are not the newest")
        val kept = posts.sumOf { post -> (post.covered + post.sent).sumOf { it.toString().length } }
        assertTrue(kept <= BOUND_BYTES, "${posts.size} posts of $kept characters were kept in $BOUND_BYTES bytes")

        // An old post that is still written to stays, without the ones between it and the newest.
        val sizes = mapOf(3L to 1, 2L to POST_CHARS, 1L to 1)
        val branches = sizes.map { (id, chars) ->
            val sent = listOf(user("branch-$id-" + "b".repeat(chars)))
            CodeModeLedgerEntry(sent, sent, emptyList(), id = id)
        }
        val state = CodeModeHistoryState("branches", branches, nextId = 4L)
        val selected = CodeModeHistoryCheckpoint.select(state, keep = 1L, budget = POST_CHARS.toLong())
        assertEquals(listOf(3L, 1L), selected.posts.map { it.id })
        assertTrue(selected.weight <= POST_CHARS, "the kept posts weigh ${selected.weight}")
    }

    @Test
    fun `the sweep removes journals unused past the cut and leaves the ones a head holds`() {
        val ledger = ledger()
        ledger.record("cold", CodeModeLedgerEntry(listOf(user("cold")), listOf(user("cold")), emptyList()))
        ledger.record("hot", CodeModeLedgerEntry(listOf(user("hot")), listOf(user("hot")), emptyList()))
        val old = FileTime.fromMillis(OLD_MS)
        Files.setLastModifiedTime(journal("cold"), old)
        Files.setLastModifiedTime(journal("hot"), old)
        val foreign = journal("cold").resolveSibling(InputDigest.hex("cold") + ".backup")
        Files.writeString(foreign, "not a file Splice wrote")
        Files.setLastModifiedTime(foreign, old)
        val swept = CodeModeHistoryStorage(stateLocation(), json, BOUND_BYTES).sweep(CUT_MS, setOf("hot"))
        assertEquals(1, swept.journals)
        assertFalse(Files.exists(journal("cold")))
        assertTrue(Files.exists(foreign), "the sweep removed a file that is not a conversation's")
        assertFalse(Files.exists(journal("cold").resolveSibling("${journal("cold").fileName}.lock")))
        assertEquals(listOf(user("hot")), ledger().entries("hot").first().sent)
        assertTrue(ledger().entries("cold").isEmpty())
    }

    private fun collected(item: WeakReference<JsonElement>): Boolean {
        repeat(20) {
            if (item.get() == null) return true
            System.gc()
        }
        return item.get() == null
    }

    private fun ledger() = CodeModeUpstreamLedger(storage = CodeModeHistoryStorage(stateLocation(), json, BOUND_BYTES))

    private fun journal(key: String) = stateLocation().dir.resolve("history").resolve(InputDigest.hex(key) + ".jsonl")

    private fun user(text: String): JsonElement = buildJsonObject {
        put("role", "user")
        put("content", JsonPrimitive(text))
    }
}

private const val BOUND_BYTES = 64L * 1024
private const val POST_CHARS = 4_000
private const val TURNS = 60
private const val OLD_MS = 1_000L
private const val CUT_MS = 2_000L
