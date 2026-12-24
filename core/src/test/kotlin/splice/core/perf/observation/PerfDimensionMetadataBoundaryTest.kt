package splice.core.perf.observation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.ElapsedClock
import splice.core.util.WallClock

internal class PerfDimensionMetadataBoundaryTest {
    @Test
    fun `recorder preserves exact accepted boundaries and redacts invalid link metadata`() {
        val emitted = mutableListOf<PerfObservation>()
        val recorder = PerfRecorder(
            PerfIdentity("boot", "build", "version", "revision"),
            PerfObserver { emitted += it; true },
            ElapsedClock { 0L },
            WallClock { 0L },
        )

        assertTrue(
            recorder.emit(
                PerfScope(head = "H".repeat(127) + "/", model = "M".repeat(129)),
                PerfEventKind.PROTOCOL_PROGRESS,
                links = PerfLinks(
                    requestId = "R".repeat(160),
                    attemptId = "A".repeat(161),
                    toolId = "tool\nsecret",
                    sessionId = "S".repeat(160),
                    traceId = "f".repeat(32),
                    spanId = "0".repeat(16),
                    parentSpanId = "a".repeat(16),
                    traceFlags = "00",
                    traceState = "vendor=account-secret",
                    turnId = "t",
                ),
            ),
        )

        val observation = emitted.single()
        assertEquals("H".repeat(127) + "/", observation.scope.head)
        assertNull(observation.scope.model)
        assertEquals("R".repeat(160), observation.links.requestId)
        assertNull(observation.links.attemptId)
        assertNull(observation.links.toolId)
        assertEquals("S".repeat(160), observation.links.sessionId)
        assertEquals("f".repeat(32), observation.links.traceId)
        assertNull(observation.links.spanId)
        assertEquals("a".repeat(16), observation.links.parentSpanId)
        assertEquals("00", observation.links.traceFlags)
        assertNull(observation.links.traceState)
        assertEquals("t", observation.links.turnId)
    }

    @Test
    fun `recorder rejects non-ASCII newline uppercase and over-limit metadata at output`() {
        val emitted = mutableListOf<PerfObservation>()
        val recorder = PerfRecorder(
            PerfIdentity("boot", "build", "version", "revision"),
            PerfObserver { emitted += it; true },
            ElapsedClock { 0L },
            WallClock { 0L },
        )

        recorder.emit(
            PerfScope(head = "_starts-with-punctuation", model = "m\nmodel"),
            PerfEventKind.PROTOCOL_PROGRESS,
            links = PerfLinks(
                requestId = "é-id",
                attemptId = "line\nbreak",
                projectId = "project/private",
                traceId = "F".repeat(32),
                spanId = "b".repeat(16),
                traceFlags = "0A",
            ),
        )

        val observation = emitted.single()
        assertEquals("unknown", observation.scope.head)
        assertNull(observation.scope.model)
        assertNull(observation.links.requestId)
        assertNull(observation.links.attemptId)
        assertNull(observation.links.projectId)
        assertNull(observation.links.traceId)
        assertEquals("b".repeat(16), observation.links.spanId)
        assertNull(observation.links.traceFlags)
    }

    @Test
    fun `no observation of a request or its attempts and tools carries text that was not checked`() {
        val emitted = mutableListOf<PerfObservation>()
        val recorder = PerfRecorder(
            PerfIdentity("boot", "build", "version", "revision"),
            PerfObserver { emitted += it; true },
            ElapsedClock { 0L },
            WallClock { 0L },
        )
        val unchecked = PerfScope(head = "head\nsecret", model = "model\nsecret", transport = "secret", work = "secret")
        val links = PerfLinks(
            sessionId = "session\nsecret",
            projectId = "project/secret",
            traceId = "secret",
            traceState = "vendor=secret",
        )

        val request = recorder.request(unchecked, 0L, 0L)
        request.observe(PerfEventKind.REQUEST_ADMITTED, mapOf("queue_wait_ms" to 1.0))
        request.update(unchecked, links)
        val attempt = request.attempt("secret")
        attempt.observe(PerfEventKind.GAP, mapOf("upstream_gap_ms" to 1.0))
        val tool = request.tool(links)
        tool.observe(PerfEventKind.TOOL_PHASE, mapOf("tool_occupied_cells" to 1.0))
        val standalone = recorder.tool(unchecked, links)
        request.observe(PerfEventKind.CLIENT_PROGRESS, mapOf("downstream_bytes" to 1.0))
        tool.finish("ok")
        standalone.finish("ok")
        attempt.finish("ok")
        request.usage(mapOf("input_tokens" to 1.0))
        request.finish("ok")

        assertEquals(
            setOf(
                PerfEventKind.REQUEST_ARRIVED, PerfEventKind.REQUEST_ADMITTED, PerfEventKind.CHECKPOINT,
                PerfEventKind.ATTEMPT_STARTED, PerfEventKind.GAP, PerfEventKind.TOOL_STARTED,
                PerfEventKind.TOOL_PHASE, PerfEventKind.CLIENT_PROGRESS, PerfEventKind.TOOL_FINISHED,
                PerfEventKind.ATTEMPT_FINISHED, PerfEventKind.REQUEST_FINISHED, PerfEventKind.USAGE_RECORDED,
            ),
            emitted.map { it.kind }.toSet(),
        )
        emitted.forEach { observation -> assertFalse("secret" in observation.toString(), observation.toString()) }
    }

    @Test
    fun `a request reports its first byte and first content once however many frames follow`() {
        val emitted = mutableListOf<PerfObservation>()
        var now = 0L
        val recorder = PerfRecorder(
            PerfIdentity("boot", "build", "version", "revision"),
            PerfObserver { emitted += it; true },
            ElapsedClock { now },
            WallClock { now },
        )
        val request = recorder.request(PerfScope(head = "head"), 0L, 0L)
        listOf(FIRST_TEXT, FIRST_TEXT, FIRST_TOOL).forEach { content ->
            now += 10
            val at = now.toDouble()
            request.observe(PerfEventKind.CLIENT_PROGRESS, mapOf(FIRST_BYTE to at))
            request.observe(PerfEventKind.CLIENT_PROGRESS, mapOf("downstream_bytes" to 5.0))
            request.observe(PerfEventKind.CONTENT_PROGRESS, mapOf(FIRST_CONTENT to at, content to at))
        }
        request.finish("ok")

        val frames = emitted.filter {
            it.kind == PerfEventKind.CLIENT_PROGRESS || it.kind == PerfEventKind.CONTENT_PROGRESS
        }
        assertEquals(
            listOf(
                mapOf(FIRST_BYTE to 10.0),
                mapOf("downstream_bytes" to 5.0),
                mapOf(FIRST_CONTENT to 10.0, FIRST_TEXT to 10.0),
                mapOf("downstream_bytes" to 5.0),
                mapOf("downstream_bytes" to 5.0),
                mapOf(FIRST_TOOL to 30.0),
            ),
            frames.map { it.values },
        )
        val finished = emitted.single { it.kind == PerfEventKind.REQUEST_FINISHED }.values
        assertEquals(
            mapOf(FIRST_BYTE to 10.0, FIRST_CONTENT to 10.0, FIRST_TEXT to 10.0, FIRST_TOOL to 30.0),
            finished - "arrival_to_terminal_ms",
        )
    }
}

private const val FIRST_BYTE = "arrival_to_first_client_byte_ms"
private const val FIRST_CONTENT = "arrival_to_first_meaningful_content_ms"
private const val FIRST_TEXT = "arrival_to_first_text_ms"
private const val FIRST_TOOL = "arrival_to_first_tool_ms"
