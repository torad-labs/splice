package splice.head.trace.body

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.PerfSnapshot
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.util.WallClock
import splice.head.syntheticWireRequest
import splice.head.trace.TraceAsk
import splice.head.trace.TraceRows
import splice.head.wire.ClientInbound
import splice.head.wire.TraceStore
import splice.head.wire.TurnIdMint
import splice.storage.ActivityDays
import splice.storage.io.AsyncFileIo
import splice.upstream.sse.WireAttempt
import splice.upstream.sse.WireResponse
import java.nio.file.Files
import java.nio.file.Path

private const val NOW = 1_789_725_600_000L
private const val HEAD = "synthetic"
private const val DAY = "synthetic-2026-09-18.jsonl"

class TraceChunkStorageTest {
    @Test
    fun `a passthrough envelope edit stores unchanged client and upstream chunks once`(@TempDir dir: Path) {
        val messages = JsonArray(
            (0 until 24).map { number ->
                JsonObject(
                    mapOf(
                        "role" to JsonPrimitive(if (number % 2 == 0) "user" else "assistant"),
                        "content" to JsonPrimitive(
                            buildString {
                                repeat(300) { line -> append("synthetic-$number-$line café 東京 λ 🧭 \" \\ \n") }
                            },
                        ),
                    ),
                )
            },
        )
        val client = JsonObject(
            linkedMapOf(
                "model" to JsonPrimitive("claude-synthetic--model"),
                "messages" to messages,
                "system" to JsonPrimitive("synthetic client guidance"),
                "tools" to JsonArray(emptyList()),
            ),
        ).toString()
        val upstream = JsonObject(
            linkedMapOf(
                "model" to JsonPrimitive("model"),
                "stream" to JsonPrimitive(true),
                "system" to JsonPrimitive("synthetic client guidance with head instructions"),
                "messages" to messages,
                "tools" to JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("synthetic_tool"))))),
            ),
        ).toString()
        write(store(dir), client, "synthetic answer", upstream)
        assertTrue(AsyncFileIo.drain())
        val raw = Files.readAllLines(dir.resolve(DAY)).map { Json.parseToJsonElement(it).jsonObject }
        val clientParts = raw.single { it.text("kind") == "turn" }.obj("client").obj("body")
            .getValue("parts").jsonArray
        val requestParts = raw.single { it.text("kind") == "attempt" }.obj("request").obj("body")
            .getValue("parts").jsonArray
        val shared = clientParts.filter { it in requestParts }
        val sharedBytes = shared.sumOf { it.jsonObject.getValue("bytes").jsonPrimitive.int }
        val allBytes = clientParts.sumOf { it.jsonObject.getValue("bytes").jsonPrimitive.int }
        assertTrue(shared.size >= clientParts.size * 3 / 4, "unchanged chunks must reuse their actual pack offsets")
        assertTrue(sharedBytes >= allBytes * 3 / 4, "unchanged payload bytes must be stored once")
        val hydrated = TraceRows(heap = splice.head.syntheticHeapBudget()).turns(dir, HEAD, TraceAsk(last = 1)).single()
        assertEquals(client, hydrated.turn?.obj("client")?.text("body"), "client bytes round trip exactly")
        assertEquals(upstream, hydrated.attempts.single().obj("request").text("body"), "upstream bytes are unchanged")
        println("TRACE_PASSTHROUGH_STORAGE shared=${shared.size}/${clientParts.size} bytes=$sharedBytes")
    }

    @Test
    fun `legacy and chunked records mix and truncation preserves exact non ASCII code units`(@TempDir dir: Path) {
        val legacy =
            """{"kind":"turn","turn":"legacy","ts":$NOW,"head":"synthetic","model":"m",""" +
                """"clientModel":"m","compact":false,"client":{"body":"old café"},"answer":{"body":"old λ"}}"""
        Files.writeString(dir.resolve(DAY), legacy + "\n")
        val text = "a😀🚀東京"
        write(store(dir, 4), text, text)
        assertTrue(AsyncFileIo.drain())
        val turns = TraceRows(heap = splice.head.syntheticHeapBudget()).turns(dir, HEAD, TraceAsk(last = 2))
        assertEquals("old café", turns.first().turn?.obj("client")?.text("body"))
        val recent = checkNotNull(turns.last().turn)
        assertEquals(text.take(4), recent.obj("client").text("body"))
        assertEquals(text.take(4), recent.obj("answer").text("body"))
        assertEquals("true", recent.obj("client").text("truncated"))
        assertEquals("true", recent.obj("answer").text("truncated"))
    }

    private fun store(dir: Path, max: Int = 1 shl 20): TraceStore {
        var id = 0
        return splice.head.syntheticTraceStore(
            ActivityDays(dir, HEAD, 7, WallClock { NOW }, true),
            HEAD,
            max,
            WallClock { NOW },
            TurnIdMint { "chunk-turn-${++id}" },
        )
    }

    private fun write(store: TraceStore, request: String, answer: String, upstream: String = request) {
        val meta = TurnMeta(
            compact = false,
            reasoning = TurnReasoning(
                showReasoning = ReasoningDisplay.OFF,
                effort = "high",
                summary = null,
                budgetTokens = null,
            ),
            route = TurnRoute(stream = true, originalModel = "m", upstreamModel = "m", clientMaxTokens = 100),
            scope = TurnScope(sessionId = "synthetic-session"),
        )
        val trace = store.begin(meta, ClientInbound("POST", "/v1/messages", emptyMap(), request))
        trace.responseText(answer)
        trace.attempted(
            WireAttempt(
                1,
                syntheticWireRequest("http://127.0.0.1:9", upstream),
                WireResponse(200, emptyMap(), null),
                null,
                1,
            ),
        )
        trace.clientFrame(answer)
        trace.finish("ok", PerfSnapshot(emptyMap(), emptyMap()))
    }

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject
    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
}
