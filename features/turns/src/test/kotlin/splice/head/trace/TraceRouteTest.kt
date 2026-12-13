// GET /api/heads/{head}/trace: what `splice trace <head>` prints, as JSON for the console.
// The files are written by the SAME TraceStore the daemon uses (TraceCommandTest's fixture), so the
// route is tested against the writer's real shape. One turn's read carries its records as written,
// headers redacted as they were stored.
package splice.head.trace

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import splice.core.memory.HeapBudget
import splice.core.memory.HeapCapacityException
import splice.core.perf.PerfSnapshot
import splice.core.storage.ActivityDays
import splice.core.storage.DayBodyBudget
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.util.AsyncFileIo
import splice.core.util.JsonWire
import splice.core.util.WallClock
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.trace.body.TraceBodyPack
import splice.head.trace.body.TracePackFormat
import splice.head.trace.body.TracePackIndex
import splice.head.wire.ClientInbound
import splice.head.wire.TurnIdMint
import splice.http.JsonReply
import splice.upstream.sse.WireAttempt
import splice.upstream.sse.WireRequest
import splice.upstream.sse.WireResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

private const val DAY_ONE = 1_789_725_600_000L // 2026-09-18T10:00Z
private const val HEAD = "openrouter"

private fun meta(session: String) = TurnMeta(
    compact = false,
    reasoning = TurnReasoning(
        showReasoning = ReasoningDisplay.TEXT,
        effort = "medium",
        summary = null,
        budgetTokens = null,
    ),
    route = TurnRoute(
        stream = true,
        originalModel = "claude-openrouter--m1",
        upstreamModel = "m1",
        clientMaxTokens = 8000,
    ),
    scope = TurnScope(sessionId = session),
)

private fun attempt(n: Int) = WireAttempt(
    attempt = 1,
    request = WireRequest(
        url = "https://openrouter.ai/api/v1/chat/completions",
        headers = mapOf("Authorization" to "[redacted]", "content-type" to "application/json"),
        body = """{"upstream":$n}""",
        encoding = null,
    ),
    response = WireResponse(status = 200, headers = mapOf("x-request-id" to "r$n"), errorText = null),
    failure = null,
    durationMs = 40,
)

private fun record(dir: Path, owner: String, at: Long, id: String): splice.head.wire.TurnTrace {
    val clock = WallClock { DAY_ONE + at }
    val days = ActivityDays(dir, owner, 7, clock, true)
    val store = splice.head.syntheticTraceStore(days, owner, 1024, clock, TurnIdMint { id })
    return store.begin(meta(id), ClientInbound("POST", "/v1/messages", emptyMap(), """{"find":"needle"}"""))
}

private fun refusal(dir: Path, owner: String, at: Long, id: String) {
    record(dir, owner, at, id).finish("refused", PerfSnapshot(emptyMap(), emptyMap()))
    assertTrue(AsyncFileIo.drain())
}

private fun delayedAttempts(dir: Path, owner: String, count: Int) {
    // Stamped before redaction, queued after the other turn finished.
    val late = record(dir, owner, 100, "waiting")
    repeat(count) { late.attempted(attempt(it)) }
    assertTrue(AsyncFileIo.drain())
}

private fun split(dir: Path) = object : TraceDirPort {
    override fun invoke(): Path = dir
    override fun keysFor(key: String) = if (key == HEAD) listOf(key, "providers.$key") else listOf(key)
}

private val noCompaction = object : HeadCompactSource {
    override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
}

private val heads = TurnsHeadLookup { name ->
    if (name == HEAD) listOf(TurnsHead(HEAD, noCompaction)) else emptyList()
}

/** Turns as the daemon writes them: turn-1 (session alpha) and turn-2 (session beta), both ended. */
private fun writeTrace(
    dir: Path,
    head: String = HEAD,
    time: Long = DAY_ONE,
    prefix: String = "turn",
    event: String = "message_start",
) {
    val ids = ArrayDeque(listOf("$prefix-1", "$prefix-2"))
    val store = splice.head.syntheticTraceStore(
        ActivityDays(dir, head, 7, WallClock { time }, true),
        head,
        maxBodyChars = 1 shl 20,
        now = WallClock { time },
        ids = TurnIdMint { ids.removeFirst() },
    )
    listOf("alpha-session", "beta-session").forEachIndexed { n, session ->
        val trace = store.begin(
            meta(session),
            ClientInbound("POST", "/v1/messages", mapOf("authorization" to "[redacted]"), """{"client":$n}"""),
        )
        trace.responseText("data: {\"n\":$n}\n\n")
        trace.attempted(attempt(n))
        trace.clientFrame("event: $event\ndata: {}\n\n")
        trace.finish("ok", PerfSnapshot(mapOf("total" to 120L + n), mapOf("in_tokens" to 3L)))
    }
    assertTrue(AsyncFileIo.drain(), "the file lane drained")
}

private fun JsonReply.json(): JsonObject = Json.parseToJsonElement(body).jsonObject

private fun JsonObject.str(name: String): String = getValue(name).jsonPrimitive.content

private fun JsonObject.hits() = getValue("hits").jsonArray.map { it.jsonObject }

class TraceSearchPageTest {
    private fun ticking(step: Long): WallClock {
        var elapsed = 0L
        return WallClock { elapsed.also { elapsed += step } }
    }

    private fun pair(dir: Path, newest: String, olderEvent: String = "message_start") {
        val older = if (newest == HEAD) "providers.$HEAD" else HEAD
        writeTrace(dir, newest, DAY_ONE + 110, "new")
        writeTrace(dir, older, DAY_ONE + 105, "old", olderEvent)
    }

    private fun assertNewest(found: JsonObject) {
        assertEquals(listOf("new-2", "new-1"), found.hits().map { it.str("turn") })
        assertEquals((DAY_ONE + 110).toString(), found.str("back_to_epoch_ms"))
        assertEquals("limit", found.str("stopped_on"))
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `a completed turn's attempt does not hand the remaining time to older matches`(
        newest: String,
        @TempDir dir: Path,
    ) = runBlocking {
        pair(dir, newest)
        val heap = splice.head.syntheticHeapBudget()
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, heap, ticking(1_800))
        assertNewest(route.search(HEAD, TraceSearchQuery("message_start", null, "2")).json())
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `an older packed reply exceeding the read share cannot block a newer page`(
        newest: String,
        @TempDir dir: Path,
    ) {
        pair(dir, newest, "message_start".padEnd(256 * 1024, 'x'))
        assertThrows(HeapCapacityException::class.java) { limitedRead(dir, "3") }
        assertNewest(limitedRead(dir, "2"))
    }

    private fun limitedRead(
        dir: Path,
        limit: String,
        needle: String = "message_start",
        since: String? = null,
    ): JsonObject = runBlocking {
        val heap = HeapBudget(Long.MAX_VALUE, 2L shl 20)
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, heap)
        route.search(HEAD, TraceSearchQuery(needle, since, limit)).json()
    }

    /** A tiny reply at the end of a busy day's real pack needs a substantial boundary index. */
    private fun busyDay(dir: Path, owner: String) {
        val file = TracePackFormat.V2.pack(dir.resolve("$owner-2026-09-18.jsonl"))
        val index = TracePackIndex(splice.head.syntheticHeapBudget())
        val budget = DayBodyBudget(minFreeBytes = 0)
        budget.withLock(dir) {
            TraceBodyPack(file, index, budget = budget).use { pack ->
                repeat(9_000) {
                    val _ = pack.put("\"entry-$it\"".toByteArray())
                }
            }
        }
    }

    private fun pageAlone(dir: Path, newest: String, since: String? = null): JsonObject {
        writeTrace(dir, newest, DAY_ONE + 110, "new", "message_start".padEnd(80 * 1024, 'x'))
        delayedAttempts(dir, newest, 2)
        val found = limitedRead(dir, "1", since = since)
        assertEquals(listOf("new-2"), found.hits().map { it.str("turn") })
        assertEquals((DAY_ONE + 110).toString(), found.str("back_to_epoch_ms"))
        assertEquals("limit", found.str("stopped_on"))
        return found
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `a page retired with rows remaining releases its index before a newer hit`(
        newest: String,
        @TempDir dir: Path,
    ) {
        val alone = pageAlone(dir, newest)
        val older = if (newest == HEAD) "providers.$HEAD" else HEAD
        busyDay(dir, older)
        writeTrace(dir, older, DAY_ONE + 105, "older")
        assertEquals(alone, limitedRead(dir, "1"))
    }

    @ParameterizedTest
    @CsvSource("$HEAD,eof", "providers.$HEAD,eof", "$HEAD,since", "providers.$HEAD,since")
    fun `a nonmatching pack releases its share at the window boundary or exhaustion`(
        newest: String,
        end: String,
        @TempDir dir: Path,
    ) {
        val older = if (newest == HEAD) "providers.$HEAD" else HEAD
        val since = (DAY_ONE + 104).toString()
        val alone = pageAlone(dir, newest, since)
        busyDay(dir, older)
        if (end == "since") refusal(dir, older, 100, "outside")
        refusal(dir, older, 105, "miss")
        assertEquals(alone, limitedRead(dir, "1", since = since))
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `an active peer pack releases its share when the newer owner needs heap`(
        newest: String,
        @TempDir dir: Path,
    ) {
        val older = if (newest == HEAD) "providers.$HEAD" else HEAD
        val alone = pageAlone(dir, newest)
        busyDay(dir, older)
        refusal(dir, older, 100, "inside-window")
        refusal(dir, older, 105, "miss")
        assertEquals(alone, limitedRead(dir, "1"))
        val two = limitedRead(dir, "2")
        assertEquals(listOf("new-2", "new-1"), two.hits().map { it.str("turn") })
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `an active peer holding a first match releases its share so two newer matches fit`(
        newest: String,
        @TempDir dir: Path,
    ) {
        val older = if (newest == HEAD) "providers.$HEAD" else HEAD
        writeTrace(dir, newest, DAY_ONE + 110, "new", "message_start".padEnd(80 * 1024, 'x'))
        delayedAttempts(dir, newest, 2)
        busyDay(dir, older)
        writeTrace(dir, older, DAY_ONE + 105, "older")
        assertNewest(limitedRead(dir, "2"))
    }

    @Test
    fun `timeout during unresolved sibling attempts returns time instead of a speculative failure`(@TempDir dir: Path) =
        runBlocking {
            pair(dir, HEAD, "message_start".padEnd(256 * 1024, 'x'))
            delayedAttempts(dir, HEAD, 48)
            val tick = ticking(TRACE_SEARCH_BUDGET_MS / 24)
            val budget = HeapBudget(Long.MAX_VALUE, 2L shl 20)
            val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, budget, tick)
            val found = route.search(HEAD, TraceSearchQuery("message_start", null, "2")).json()
            assertEquals("time", found.str("stopped_on"))
            assertTrue(found.hits().isEmpty())
        }

    @Test
    fun `timeout right after buffering a newer sibling turn never surfaces an older speculative failure`(
        @TempDir dir: Path,
    ) = runBlocking {
        pair(dir, HEAD, "message_start".padEnd(256 * 1024, 'x'))
        delayedAttempts(dir, HEAD, 2)
        for (ticks in 1..12) {
            var calls = 0
            val clock = WallClock { if (calls++ >= ticks) TRACE_SEARCH_BUDGET_MS else 0L }
            val budget = HeapBudget(Long.MAX_VALUE, 2L shl 20)
            val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, budget, clock)
            val found = route.search(HEAD, TraceSearchQuery("message_start", null, "2")).json()
            val stop = found.str("stopped_on")
            assertTrue(stop == "time" || stop == "limit", "ticks=$ticks stop=$stop")
        }
    }

    @Test
    fun `a failed provisional read leaves room for a newer page but still fails when needed`(@TempDir dir: Path) {
        val alone = pageAlone(dir, HEAD)
        val older = "providers.$HEAD"
        busyDay(dir, older)
        writeTrace(dir, older, DAY_ONE + 105, "older", "message_start".padEnd(256 * 1024, 'x'))
        assertEquals(alone, limitedRead(dir, "1"))
        assertThrows(HeapCapacityException::class.java) { limitedRead(dir, "3") }
    }

    @Test
    fun `cancelling with an open pack leaves the same route ready for a newer page`(@TempDir dir: Path) {
        val alone = pageAlone(dir, HEAD)
        val older = "providers.$HEAD"
        busyDay(dir, older)
        delayedAttempts(dir, older, 48)
        refusal(dir, older, 105, "miss")
        delayedAttempts(dir, HEAD, 48)

        val time = ticking(500)
        var cancelled = false
        val clock = WallClock {
            if (cancelled) return@WallClock DAY_ONE
            val now = time()
            if (now >= TRACE_SEARCH_BUDGET_MS / 2) {
                cancelled = true
                throw CancellationException("caller stopped")
            }
            now
        }
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, HeapBudget(Long.MAX_VALUE, 2L shl 20), clock)
        fun read(since: String?) = runBlocking {
            route.search(HEAD, TraceSearchQuery("message_start", since, "1")).json()
        }

        assertThrows(CancellationException::class.java) { read(null) }
        assertEquals(alone, read((DAY_ONE + 106).toString()))
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `one unfinished attempt cannot make an oversized older reply mandatory`(
        newest: String,
        @TempDir dir: Path,
    ) {
        pair(dir, newest, "message_start".padEnd(256 * 1024, 'x'))
        record(dir, newest, 111, "unfinished").attempted(attempt(1))
        assertTrue(AsyncFileIo.drain())

        assertThrows(HeapCapacityException::class.java) { limitedRead(dir, "3") }
        assertNewest(limitedRead(dir, "2"))
    }

    private fun unfinished(dir: Path, owner: String, at: Long, count: Int) {
        repeat(count) { record(dir, owner, at, "waiting-$it").attempted(attempt(it)) }
        assertTrue(AsyncFileIo.drain())
        val file = dir.resolve("$owner-2026-09-18.jsonl")
        Files.writeString(file, "{\n".repeat(count), StandardOpenOption.APPEND)
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `interleaved matches fill each page before a required oversized body regardless of attempt order`(
        newest: String,
        @TempDir dir: Path,
    ) {
        val peer = if (newest == HEAD) "providers.$HEAD" else HEAD
        val expected = listOf("late", "middle", "early").flatMap { listOf("$it-2", "$it-1") }
        for (stamp in listOf(90L, 130L)) {
            for (depth in listOf(3, 12)) {
                val folder = Files.createDirectory(dir.resolve("$stamp-$depth"))
                writeTrace(folder, peer, DAY_ONE + 105, "old", "target".padEnd(256 * 1024, 'x'))
                writeTrace(folder, newest, DAY_ONE + 110, "early", "target")
                writeTrace(folder, peer, DAY_ONE + 115, "middle", "target")
                writeTrace(folder, newest, DAY_ONE + 120, "late", "target")
                writeTrace(folder, newest, DAY_ONE + 125, "miss", "unrelated")
                unfinished(folder, newest, stamp, depth)

                for (size in 1..expected.size) {
                    val found = limitedRead(folder, size.toString(), "target")
                    assertEquals(expected.take(size), found.hits().map { it.str("turn") }, "$stamp/$depth/$size")
                    assertEquals("limit", found.str("stopped_on"))
                    assertEquals((DAY_ONE + 120 - 5 * ((size - 1) / 2)).toString(), found.str("back_to_epoch_ms"))
                }
                assertThrows(HeapCapacityException::class.java) { limitedRead(folder, "7", "target") }
                assertThrows(HeapCapacityException::class.java) { limitedRead(folder, "1", "not present") }
            }
        }
    }

    @Test
    fun `caller cancellation during an unresolved search is not a partial page or a capacity failure`(
        @TempDir dir: Path,
    ) {
        pair(dir, HEAD, "message_start".padEnd(256 * 1024, 'x'))
        unfinished(dir, HEAD, 111, 48)
        var elapsed = 0L
        val clock = WallClock {
            if (elapsed >= TRACE_SEARCH_BUDGET_MS / 2) throw CancellationException("caller stopped")
            elapsed.also { elapsed += 500L }
        }
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, HeapBudget(Long.MAX_VALUE, 2L shl 20), clock)
        assertThrows(CancellationException::class.java) {
            runBlocking { route.search(HEAD, TraceSearchQuery("message_start", null, "2")) }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `unrelated attempts after an observed completion cannot starve the sibling`(
        owner: String,
        @TempDir dir: Path,
    ) = runBlocking {
        val sibling = if (owner == HEAD) "providers.$HEAD" else HEAD
        delayedAttempts(dir, owner, 48)
        refusal(dir, owner, 110, "latest")
        refusal(dir, sibling, 105, "next")
        val tick = ticking(TRACE_SEARCH_BUDGET_MS / 24)
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, splice.head.syntheticHeapBudget(), tick)
        val partial = route.search(HEAD, TraceSearchQuery("needle", null, "2")).json()
        assertEquals(listOf("latest", "next"), partial.hits().map { it.str("turn") })
        assertEquals((DAY_ONE + 105).toString(), partial.str("back_to_epoch_ms"))
        assertEquals("time", partial.str("stopped_on"))
    }

    @Test
    fun `a deadline crossed finishing a refusal matters only if work remains`(@TempDir dir: Path) = runBlocking {
        suspend fun search(): JsonObject {
            val tick = ticking(TRACE_SEARCH_BUDGET_MS / 3)
            val route = TraceRoute(heads, { dir }, Dispatchers.Unconfined, splice.head.syntheticHeapBudget(), tick)
            return route.search(HEAD, TraceSearchQuery("needle", null, null)).json()
        }

        refusal(dir, HEAD, 105, "first")
        val whole = search()
        assertEquals(listOf("first"), whole.hits().map { it.str("turn") })
        assertEquals((DAY_ONE + 105).toString(), whole.str("back_to_epoch_ms"))
        assertEquals(JsonPrimitive(null as String?), whole.getValue("stopped_on"))

        refusal(dir, HEAD, 110, "last")
        val partial = search()
        assertEquals(listOf("last"), partial.hits().map { it.str("turn") })
        assertEquals((DAY_ONE + 110).toString(), partial.str("back_to_epoch_ms"))
        assertEquals("time", partial.str("stopped_on"))
    }
}

class TraceRouteTest {

    @Test
    fun `both transcript readers select the newest captured request across the two routes`(@TempDir dir: Path) {
        val sent = TraceSessionSent(split(dir))
        writeTrace(dir)
        writeTrace(dir, "providers.$HEAD", DAY_ONE + 10, "direct")
        writeTrace(dir, "unrelated", DAY_ONE + 20, "other")
        assertEquals("direct-2", sent.newest(HEAD, "beta-session")?.turnId)
        requireNotNull(sent.open(HEAD, "beta-session")).use { reader ->
            assertEquals("direct-2", reader.turnId)
            assertEquals("""{"client":1}""", reader.open().use { it.readText() })
        }
        writeTrace(dir, HEAD, DAY_ONE + 30, "again")
        assertEquals("again-2", sent.newest(HEAD, "beta-session")?.turnId)
        assertEquals("again-2", sent.open(HEAD, "beta-session")?.use { it.turnId })
        assertEquals("direct-2", sent.newest("providers.$HEAD", "beta-session")?.turnId)
    }

    @Test
    fun `activity limits and orders hits across only the stores sharing its identity`(@TempDir dir: Path) =
        runBlocking {
            writeTrace(dir, HEAD, DAY_ONE, "older")
            writeTrace(dir, "providers.$HEAD", DAY_ONE + 10, "new")
            writeTrace(dir, "unrelated", DAY_ONE + 20, "other")
            val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, heap = splice.head.syntheticHeapBudget())
            val limited = route.search(HEAD, TraceSearchQuery("message_start", null, "3")).json()
            assertEquals(listOf("new-2", "new-1", "older-2"), limited.hits().map { it.str("turn") })
            assertEquals("limit", limited.str("stopped_on"))
            val recent = route.search(HEAD, TraceSearchQuery("message_start", (DAY_ONE + 1).toString(), null)).json()
            assertEquals(listOf("new-2", "new-1"), recent.hits().map { it.str("turn") })
        }

    @Test
    fun `a shared deadline searches the latest turns first regardless of owner order`(@TempDir dir: Path) =
        runBlocking {
            val owners = listOf(HEAD, "providers.$HEAD")
            for ((index, newer) in owners.withIndex()) {
                val folder = Files.createDirectory(dir.resolve(index.toString()))
                val older = owners.single { it != newer }
                // Enough real packed nonmatching turns to spend the entire budget in the older store.
                repeat(12) { writeTrace(folder, older, DAY_ONE, "old-$it") }
                writeTrace(folder, newer, DAY_ONE + 10, "new", "recent_hit")
                var elapsed = 0L
                val tick = WallClock { elapsed.also { elapsed += TRACE_SEARCH_BUDGET_MS / 24 } }
                val heap = splice.head.syntheticHeapBudget()
                val route = TraceRoute(heads, split(folder), Dispatchers.Unconfined, heap, tick)
                val found = route.search(HEAD, TraceSearchQuery("recent_hit", null, null)).json()
                assertEquals(listOf("new-2", "new-1"), found.hits().map { it.str("turn") }, newer)
                assertEquals(DAY_ONE.toString(), found.str("back_to_epoch_ms"))
                assertEquals("time", found.str("stopped_on"))
            }
        }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `older unfinished attempts cannot starve the latest hits before the shared deadline`(
        unfinished: String,
        @TempDir dir: Path,
    ) = runBlocking {
        val newest = if (unfinished == HEAD) "providers.$HEAD" else HEAD
        val time = WallClock { DAY_ONE }
        val days = ActivityDays(dir, unfinished, 7, time, true)
        val store = splice.head.syntheticTraceStore(days, unfinished, 1024, time)
        val pending = store.begin(meta("waiting"), ClientInbound("POST", "/v1/messages", emptyMap(), "{}"))
        repeat(48) { pending.attempted(attempt(it)) }
        writeTrace(dir, newest, DAY_ONE + 10, "new", "recent_hit")
        writeTrace(dir, "unrelated", DAY_ONE + 20, "private", "recent_hit")

        var elapsed = 0L
        val tick = WallClock { elapsed.also { elapsed += TRACE_SEARCH_BUDGET_MS / 24 } }
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, splice.head.syntheticHeapBudget(), tick)
        val found = route.search(HEAD, TraceSearchQuery("recent_hit", null, null)).json()
        assertEquals(listOf("new-2", "new-1"), found.hits().map { it.str("turn") })
        assertEquals("time", found.str("stopped_on"))
        assertEquals((DAY_ONE + 10).toString(), found.str("back_to_epoch_ms"))
    }

    @Test
    fun `a delayed attempt before since cannot cut off a newer completion`(@TempDir dir: Path) {
        refusal(dir, HEAD, 110, "new")
        delayedAttempts(dir, HEAD, 1)
        val found = search(dir, "needle", since = (DAY_ONE + 105).toString()).json()
        assertEquals(listOf("new"), found.hits().map { it.str("turn") })
        assertEquals((DAY_ONE + 110).toString(), found.str("back_to_epoch_ms"))
        assertEquals(JsonPrimitive(null as String?), found.getValue("stopped_on"))
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `a full page remains provisional behind several delayed attempts in either store`(
        owner: String,
        @TempDir dir: Path,
    ) = runBlocking {
        val sibling = if (owner == HEAD) "providers.$HEAD" else HEAD
        refusal(dir, owner, 110, "new")
        delayedAttempts(dir, owner, 5)
        refusal(dir, sibling, 105, "other")
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, splice.head.syntheticHeapBudget())
        val found = route.search(HEAD, TraceSearchQuery("needle", null, "1")).json()
        assertEquals(listOf("new"), found.hits().map { it.str("turn") })
        assertEquals("limit", found.str("stopped_on"))
        assertEquals((DAY_ONE + 110).toString(), found.str("back_to_epoch_ms"))

        val whole = route.search(HEAD, TraceSearchQuery("needle", null, "2")).json()
        assertEquals(listOf("new", "other"), whole.hits().map { it.str("turn") })
        assertEquals((DAY_ONE + 105).toString(), whole.str("back_to_epoch_ms"))
        assertEquals(JsonPrimitive(null as String?), whole.getValue("stopped_on"))
    }

    @ParameterizedTest
    @ValueSource(strings = [HEAD, "providers.$HEAD"])
    fun `time leaves the visible provisional hit when a sibling has only attempts and torn rows`(
        owner: String,
        @TempDir dir: Path,
    ) = runBlocking {
        val sibling = if (owner == HEAD) "providers.$HEAD" else HEAD
        refusal(dir, owner, 105, "visible")
        delayedAttempts(dir, sibling, 48)
        val file = dir.resolve("$sibling-2026-09-18.jsonl")
        Files.writeString(file, "{\n".repeat(48), StandardOpenOption.APPEND)
        var elapsed = 0L
        val tick = WallClock { elapsed.also { elapsed += TRACE_SEARCH_BUDGET_MS / 24 } }
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, splice.head.syntheticHeapBudget(), tick)
        val found = route.search(HEAD, TraceSearchQuery("needle", null, "1")).json()
        assertEquals(listOf("visible"), found.hits().map { it.str("turn") })
        assertEquals("time", found.str("stopped_on"))
        assertEquals((DAY_ONE + 105).toString(), found.str("back_to_epoch_ms"))
    }

    @Test
    fun `a refusal filling the page at exact EOF has no unread rows`(@TempDir dir: Path) {
        refusal(dir, HEAD, 110, "only")
        val found = search(dir, "needle", limit = "1").json()
        assertEquals(listOf("only"), found.hits().map { it.str("turn") })
        assertEquals(JsonPrimitive(null as String?), found.getValue("stopped_on"))
        assertEquals((DAY_ONE + 110).toString(), found.str("back_to_epoch_ms"))
    }

    @Test
    fun `search reaches packed replies across rolled generations and a day boundary`(@TempDir dir: Path) {
        val tomorrow = DAY_ONE + 86_400_000L
        val day = dir.resolve("$HEAD-2026-09-19.jsonl")
        writeTrace(dir, time = DAY_ONE, prefix = "yesterday", event = "match_yesterday")
        writeTrace(dir, time = tomorrow, prefix = "first", event = "match_first")
        Files.move(day, day.resolveSibling("${day.fileName}.2"))
        writeTrace(dir, time = tomorrow + 10, prefix = "second", event = "match_second")
        Files.move(day, day.resolveSibling("${day.fileName}.1"))
        writeTrace(dir, time = tomorrow + 20, prefix = "latest", event = "match_latest")
        assertTrue(Files.size(TracePackFormat.V2.pack(day)) > 0L)

        val found = search(dir, "match_").json()
        val order = listOf("latest", "second", "first", "yesterday")
        assertEquals(order.flatMap { listOf("$it-2", "$it-1") }, found.hits().map { it.str("turn") })
        assertEquals(DAY_ONE.toString(), found.str("back_to_epoch_ms"))
        assertEquals(JsonPrimitive(null as String?), found.getValue("stopped_on"))
    }

    @Test
    fun `a combined page and its oldest timestamp follow interleaved stores and the inclusive window`(
        @TempDir dir: Path,
    ) = runBlocking {
        writeTrace(dir, HEAD, DAY_ONE, "past")
        writeTrace(dir, "providers.$HEAD", DAY_ONE + 10, "middle")
        writeTrace(dir, HEAD, DAY_ONE + 20, "recent")
        val route = TraceRoute(heads, split(dir), Dispatchers.Unconfined, heap = splice.head.syntheticHeapBudget())
        val limited = route.search(HEAD, TraceSearchQuery("message_start", null, "3")).json()
        assertEquals(listOf("recent-2", "recent-1", "middle-2"), limited.hits().map { it.str("turn") })
        assertEquals("limit", limited.str("stopped_on"))
        assertEquals((DAY_ONE + 10).toString(), limited.str("back_to_epoch_ms"))
        val since = (DAY_ONE + 10).toString()
        val exhausted = route.search(HEAD, TraceSearchQuery("missing", since, null)).json()
        assertTrue(exhausted.hits().isEmpty())
        assertEquals(since, exhausted.str("back_to_epoch_ms"))
        assertEquals(JsonPrimitive(null as String?), exhausted.getValue("stopped_on"))
    }

    private fun route(dir: Path?) = TraceRoute(
        heads,
        { dir },
        Dispatchers.Unconfined,
        heap = splice.head.syntheticHeapBudget(),
    )

    private fun read(dir: Path?, turn: String? = "turn-1", head: String = HEAD) =
        runBlocking { route(dir).read(head, turn) }

    private fun documentTrace(dir: Path, body: String) {
        val store = splice.head.syntheticTraceStore(
            ActivityDays(dir, HEAD, 7, WallClock { DAY_ONE }, true),
            HEAD,
            maxBodyChars = 1 shl 20,
            now = WallClock { DAY_ONE },
            ids = TurnIdMint { "document-turn" },
        )
        val trace = store.begin(meta("alpha-session"), ClientInbound("POST", "/v1/messages", emptyMap(), body))
        trace.attempted(attempt(1))
        trace.finish("ok", PerfSnapshot(mapOf("total" to 120L), emptyMap()))
        assertTrue(AsyncFileIo.drain())
    }

    private fun document(dir: Path, path: String = "", offset: String? = null): JsonReply = runBlocking {
        route(dir).read(
            HEAD,
            "document-turn",
            document = TraceDocumentQuery("document-turn", "turn", "client", path, offset),
        )
    }

    @Test
    fun `outline defers every body while full export preserves the original records`(@TempDir dir: Path) {
        val body = JsonWire.string(buildJsonObject { put("document", "private-body-marker".repeat(10_000)) })
        documentTrace(dir, body)
        val outline = runBlocking { route(dir).read(HEAD, "document-turn", outline = true) }

        assertEquals(HttpStatusCode.OK, outline.status)
        assertTrue(outline.body.contains("body_deferred"))
        assertFalse(outline.body.contains("private-body-marker"))
        assertFalse(outline.body.contains(TRACE_SOURCE_DAY))
        assertTrue(outline.body.length < 4_000)
        val records = read(dir, "document-turn").json().getValue("records").jsonArray
        assertEquals(body, records.last().jsonObject.getValue("client").jsonObject.str("body"))
    }

    @Test
    fun `document objects and arrays return bounded pages without nested content`(@TempDir dir: Path) {
        val messages = JsonArray((0 until 70).map { index -> buildJsonObject { put("content", "message-$index") } })
        documentTrace(dir, JsonWire.string(buildJsonObject { put("messages", messages) }))

        val root = document(dir).json()
        assertEquals("object", root.str("type"))
        assertFalse(root.toString().contains("message-69"))
        val first = document(dir, "/messages").json()
        assertEquals(25, first.getValue("children").jsonArray.size)
        assertEquals("25", first.str("next"))
        assertFalse(first.toString().contains("message-0"))
        val last = document(dir, "/messages", "50").json()
        assertEquals(20, last.getValue("children").jsonArray.size)
        assertEquals("50", last.getValue("children").jsonArray.first().jsonObject.str("key"))
        assertEquals(kotlinx.serialization.json.JsonNull, last["next"])
        assertEquals("message-69", document(dir, "/messages/69/content").json().str("value"))
    }

    @Test
    fun `large text pages preserve Unicode escapes and pointer keys exactly`(@TempDir dir: Path) {
        val text = "a".repeat(16_383) + "🦊" + "\n\"\\" + "z".repeat(20_000)
        documentTrace(dir, JsonWire.string(buildJsonObject { put("a/b~c", text) }))
        val rebuilt = StringBuilder()
        var cursor: String? = null
        do {
            val reply = document(dir, "/a~1b~0c", cursor)
            assertEquals(HttpStatusCode.OK, reply.status, reply.body)
            val page = reply.json()
            assertTrue(page.str("value").length <= 16_385)
            rebuilt.append(page.str("value"))
            cursor = page["next"]?.takeUnless { it == kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.content
        } while (cursor != null)
        assertEquals(text, rebuilt.toString())
    }

    @Test
    fun `invalid document cursors and pointers are refused instead of returning empty content`(@TempDir dir: Path) {
        documentTrace(dir, """{"messages":[]}""")
        assertEquals(HttpStatusCode.BadRequest, document(dir, offset = "-1").status)
        assertEquals(HttpStatusCode.BadRequest, document(dir, "/bad~9path").status)
        assertEquals(HttpStatusCode.BadRequest, document(dir, offset = "not-a-cursor").status)
    }

    @Test
    fun `one turn carries its records as written - bodies whole, headers as redacted`(@TempDir dir: Path) {
        writeTrace(dir)

        val reply = read(dir, turn = "turn-2")

        assertEquals(HttpStatusCode.OK, reply.status)
        val payload = reply.json()
        val records = payload.getValue("records").jsonArray.map { it.jsonObject }
        assertEquals(listOf("attempt", "turn"), records.map { it.str("kind") })
        val request = records.first().getValue("request").jsonObject
        assertEquals("""{"upstream":1}""", request.str("body"))
        assertEquals("[redacted]", request.getValue("headers").jsonObject.str("Authorization"))
        assertEquals("""{"client":1}""", records.last().getValue("client").jsonObject.str("body"))
        assertFalse(reply.body.contains("{\\\"upstream\\\":0}"), "the other turn is not served")
    }

    @Test
    fun `a missing turn, no turn, an unknown head and an unwired dir each answer in words`(@TempDir dir: Path) {
        writeTrace(dir)

        val missing = read(dir, turn = "turn-9")
        assertEquals(HttpStatusCode.BadRequest, missing.status)
        assertTrue(missing.body.contains("no turn turn-9 in $HEAD's trace"), missing.body)
        val unknown = read(dir, head = "nope")
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
        assertTrue(unknown.body.contains("unknown head: nope"), unknown.body)
        val none = read(dir, turn = null)
        assertEquals(HttpStatusCode.BadRequest, none.status)
        assertTrue(none.body.contains(TRACE_NO_TURN), none.body)
        val unwired = read(null)
        assertEquals(HttpStatusCode.ServiceUnavailable, unwired.status)
        assertTrue(unwired.body.contains(TRACE_UNWIRED), unwired.body)
    }

    @Test
    fun `a trace dir that cannot be read fails in words, never an empty list`(@TempDir tmp: Path) {
        val notADir = Files.writeString(tmp.resolve("trace"), "a file where the directory should be")

        val reply = read(notADir)

        assertEquals(HttpStatusCode.InternalServerError, reply.status)
        assertTrue(reply.body.contains("cannot read $HEAD's trace under $notADir"), reply.body)
    }

    private fun searchWith(
        dir: Path?,
        query: TraceSearchQuery,
        clock: WallClock = WallClock { DAY_ONE },
        head: String = HEAD,
    ) = runBlocking {
        TraceRoute(heads, { dir }, Dispatchers.Unconfined, heap = splice.head.syntheticHeapBudget(), clock = clock)
            .search(head, query)
    }

    private fun search(dir: Path?, q: String?, since: String? = null, limit: String? = null) =
        searchWith(dir, TraceSearchQuery(q, since, limit))

    @Test
    fun `a search finds the turn whose sent body holds the words, and the turn whose returned body does`(
        @TempDir dir: Path,
    ) {
        writeTrace(dir)

        val sent = search(dir, "\"client\":1").json().hits().single()
        assertEquals("turn-2", sent.str("turn"))
        assertEquals("sent", sent.str("where"))
        assertEquals("beta-session", sent.str("session"))
        assertEquals("ok", sent.str("outcome"), "a hit carries its turn's own ending")
        assertEquals("m1", sent.str("model"))
        assertTrue(sent.str("text").contains("\"client\":1"), sent.str("text"))
        val returned = search(dir, "message_start").json().hits()
        assertEquals(listOf("turn-2", "turn-1"), returned.map { it.str("turn") }, "newest first")
        assertEquals(setOf("returned"), returned.map { it.str("where") }.toSet())
        assertTrue(search(dir, "no such words anywhere").json().hits().isEmpty())
    }

    @Test
    fun `a search is case-blind and says how far back it read`(@TempDir dir: Path) {
        writeTrace(dir)

        val reply = search(dir, "MESSAGE_START").json()
        assertEquals(2, reply.hits().size)
        assertEquals(DAY_ONE.toString(), reply.str("back_to_epoch_ms"))
        assertEquals(JsonPrimitive(null as String?), reply.getValue("stopped_on"), "it read to the store's start")
    }

    @Test
    fun `a search that stops on its limit says so, and one that stops on its time says so`(@TempDir dir: Path) {
        writeTrace(dir)

        val limited = search(dir, "message_start", limit = "1").json()
        assertEquals(listOf("turn-2"), limited.hits().map { it.str("turn") })
        assertEquals("limit", limited.str("stopped_on"))
        var now = 0L
        val tick = WallClock { now.also { now += TRACE_SEARCH_BUDGET_MS } }
        val slow = searchWith(dir, TraceSearchQuery("message_start", null, null), tick).json()
        assertEquals("time", slow.str("stopped_on"))
        assertEquals(JsonPrimitive(null as String?), slow.getValue("back_to_epoch_ms"), "it opened no turn")
    }

    @Test
    fun `a search reads back only as far as since`(@TempDir dir: Path) {
        writeTrace(dir)

        val reply = search(dir, "message_start", since = (DAY_ONE + 1).toString()).json()

        assertTrue(reply.hits().isEmpty())
    }

    @Test
    fun `an unrecognized row cannot close the search window before a completed turn`(@TempDir dir: Path) {
        writeTrace(dir)
        val foreign = """{"kind":"foreign","turn":"ignored","ts":${DAY_ONE - 1}}"""
        Files.writeString(dir.resolve("$HEAD-2026-09-18.jsonl"), "$foreign\n", StandardOpenOption.APPEND)

        val found = search(dir, "message_start", since = DAY_ONE.toString()).json()
        assertEquals(listOf("turn-2", "turn-1"), found.hits().map { it.str("turn") })
        assertEquals(DAY_ONE.toString(), found.str("back_to_epoch_ms"))
    }

    @Test
    fun `a search too short, a bad bound, an unknown head and an unwired dir each answer in words`(@TempDir dir: Path) {
        writeTrace(dir)

        listOf(null, "", " ", "a").forEach { q ->
            val refused = search(dir, q)
            assertEquals(HttpStatusCode.BadRequest, refused.status, "$q")
            assertTrue(refused.body.contains(SEARCH_TOO_SHORT), refused.body)
        }
        assertTrue(search(dir, "ab", since = "x").body.contains(SEARCH_BAD_SINCE))
        listOf("0", "-1", "x").forEach { limit ->
            assertTrue(search(dir, "ab", limit = limit).body.contains(SEARCH_BAD_LIMIT), limit)
        }
        val unknown = searchWith(dir, TraceSearchQuery("ab", null, null), head = "nope")
        assertTrue(unknown.body.contains("unknown head: nope"), unknown.body)
        assertEquals(HttpStatusCode.ServiceUnavailable, search(null, "ab").status)
    }
}
