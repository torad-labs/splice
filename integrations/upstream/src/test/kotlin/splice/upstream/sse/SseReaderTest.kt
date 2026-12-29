// PORT-OF: the sseEvents pins from server/test/codex-proxy.test.mjs @ pre-public-port-baseline — UTF-8 split
// across chunk boundaries, partial-line carry, [DONE]/empty/malformed skip, CRLF tolerance,
// onBytes touch per raw read.
package splice.upstream.sse

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import splice.upstream.failure.SseSpuriousWakeupException
import splice.upstream.transport.TornChannel

class SseReaderTest {

    /** The "v" values read from [chunks]. Each chunk is written only once the reader has taken the one before, so every
     *  chunk is a read of its own and what it splits really is split. */
    private fun runReader(vararg chunks: ByteArray, onRawText: RawTextObserver? = null): List<String> {
        var reads = 0
        var texts: List<String> = emptyList()
        val malformed = mutableListOf<String>()
        runTest {
            val channel = ByteChannel()
            val taken = Channel<Unit>(Channel.UNLIMITED)
            launch {
                for (chunk in chunks) {
                    channel.writeFully(chunk)
                    channel.flush()
                    taken.receive()
                }
                channel.close(null)
            }
            val reader = SseReader(
                onBytes = {
                    reads++
                    val _ = taken.trySend(Unit)
                },
                onMalformed = { malformed.add(it) },
                onRawText = onRawText,
            )
            texts = reader.sseJsonEvents(channel).toList().map { it["v"]?.jsonPrimitive?.content ?: it.toString() }
        }
        assertEquals(chunks.size, reads, "one read for each chunk")
        assertEquals(emptyList<String>(), malformed)
        return texts
    }

    @Test
    fun `multibyte utf8 split across chunk boundary decodes intact`() {
        val whole = "data: {\"v\":\"héllo — ünïcode\"}\n\n".toByteArray()
        // split INSIDE the é multi-byte sequence
        val cut = whole.indexOfFirst { it == 'h'.code.toByte() } + 2
        val events = runReader(whole.copyOfRange(0, cut), whole.copyOfRange(cut, whole.size))
        assertEquals(listOf("héllo — ünïcode"), events)
    }

    // REGRESSION (claude-kimi empty-200, 2026-07-18): api.kimi.com/coding emits spec-valid SSE
    // WITHOUT the space after the colon (`data:{…}`). The old `"data: "` prefix match dropped
    // every kimi frame — 13KB of SSE in, zero events out, "stream ended without a terminal event".
    // Restructured for G12 (WHATWG blank-line dispatch): [DONE]/empty/spaced are now SEPARATE
    // blank-line-terminated events (they were crammed into one, valid only under per-line dispatch);
    // the no-space-after-colon parse and the [DONE]/empty skips are still exactly what's exercised.
    @Test
    fun `data lines without space after colon parse (kimi wire format)`() {
        val events = runReader(
            (
                "event:message_start\n" +
                    "data:{\"v\":\"kimi\"}\n\n" +
                    "data:[DONE]\n\n" +
                    "data:\n\n" +
                    "data: {\"v\":\"spaced\"}\n\n"
                ).toByteArray(),
        )
        assertEquals(listOf("kimi", "spaced"), events)
    }

    // G2 (zero-event classification): onRawText must expose the FULL decoded body — even a non-SSE
    // page with no `data:` prefix (the empty-200 dead-head shape) — reassembled across chunk edges.
    @Test
    fun `onRawText captures the full decoded body text across chunk boundaries`() {
        val captured = StringBuilder()
        val events = runReader(
            "<html><body>Unauthor".toByteArray(),
            "ized</body></html>".toByteArray(),
            onRawText = {
                captured.append(it)
                true
            },
        )
        assertEquals(emptyList<String>(), events)
        assertEquals("<html><body>Unauthorized</body></html>", captured.toString())
    }

    @Test
    fun `unterminated line is rejected at the configured safety limit`() = runTest {
        val channel = ByteReadChannel("x".repeat(64))
        val reader = SseReader(maxLineChars = 16)
        assertEquals(emptyList<JsonObject>(), reader.sseJsonEvents(channel).toList())
        assertEquals(16, reader.exceeded?.limit)
    }

    @Test
    fun `multi-line event is rejected at the configured safety limit`() = runTest {
        val channel = ByteReadChannel("data: 12345678\ndata: 90\n\n")
        val reader = SseReader(maxLineChars = 64, maxEventChars = 8)
        assertEquals(emptyList<JsonObject>(), reader.sseJsonEvents(channel).toList())
        assertEquals("SSE event", reader.exceeded?.kind)
    }

    // REGRESSION (600%-CPU incident, 2026-07-18): a torn/half-closed upstream where readAvailable
    // returns 0 WITHOUT suspending. The old `while (readAvailable() == 0)` loop had no suspension or
    // cancellation point on that path — it hot-spun a core forever and could not be cancelled when
    // the client had already disconnected. The reader must instead TERMINATE promptly, and its bound's
    // exhaustion throws (UP-005), distinguishable from a clean EOF. A reader that spins again meets
    // TornChannel's own, later limit, which is another exception.
    @Test
    fun `torn channel that never yields bytes terminates instead of hot-spinning`() = runTest {
        val _ = assertThrows<SseSpuriousWakeupException> {
            SseReader().sseJsonEvents(TornChannel()).count()
        }
    }

    // G12 (WHATWG HTML §9.2 event-stream assembly): table-driven coverage of the behaviors the old
    // incident-driven parser mishandled — multi-line data joined with LF, lone-CR terminators, a CRLF
    // split exactly across a chunk boundary, a leading BOM, and discard-pending-at-EOF. Each row is
    // (name, chunks, expected event "v" values); reuses runReader so it exercises the real read loop.
    @ParameterizedTest(name = "{0}")
    @MethodSource("whatwgCases")
    fun `whatwg event-stream assembly`(name: String, chunks: List<ByteArray>, expected: List<String>) {
        val events = runReader(*chunks.toTypedArray())
        assertEquals(expected, events, name)
    }

    private companion object {
        @JvmStatic
        fun whatwgCases(): List<Arguments> = listOf(
            // two data lines each holding a JSON fragment invalid alone, joined with LF into one event
            Arguments.of(
                "multi-line data joined with LF merges to one JSON event",
                listOf("data: {\"v\":\ndata: \"merged\"}\n\n".toByteArray()),
                listOf("merged"),
            ),
            // lone CR as BOTH the line terminator and (a second CR) the blank-line event terminator
            Arguments.of(
                "lone-CR terminates both line and event, two independent events",
                listOf("data: {\"v\":\"one\"}\r\rdata: {\"v\":\"two\"}\r\r".toByteArray()),
                listOf("one", "two"),
            ),
            // the CR ends chunk 1, the LF opens chunk 2 — pendingCR must carry the CRLF across the edge
            Arguments.of(
                "CRLF split exactly across two chunks yields exactly one event",
                listOf("data: {\"v\":\"split\"}\r".toByteArray(), "\n\r\n".toByteArray()),
                listOf("split"),
            ),
            Arguments.of(
                "leading BOM on the first chunk is stripped and the event parses",
                listOf("\uFEFFdata: {\"v\":\"bom\"}\n\n".toByteArray()),
                listOf("bom"),
            ),
            // Deliberate behavior change from the old per-line-dispatch code (WHATWG discard-pending-
            // at-EOF): a complete data line with NO trailing blank line before close is an INCOMPLETE
            // event and must not emit — a torn connection's trailing fragment can never masquerade as
            // a finished frame (AGENTS.md L3, honest failures; this is what the old code got wrong).
            Arguments.of(
                "pending buffer discarded at EOF, no trailing blank line emits nothing",
                listOf("data: {\"v\":\"lost\"}\n".toByteArray()),
                emptyList<String>(),
            ),
            // an empty data line contributes nothing, locking in the dataBuffer-emptiness simplification
            Arguments.of(
                "interleaved empty and non-empty data in one event ignores the empty line",
                listOf("data: \ndata: {\"v\":\"ok\"}\n\n".toByteArray()),
                listOf("ok"),
            ),
        )
    }
}
