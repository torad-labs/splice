package splice.usage.sources

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.PerfTurnIds
import splice.core.perf.TurnPerf
import splice.head.perf.PerfAccount
import splice.head.perf.PerfFailure
import splice.head.perf.PerfRowMeta
import splice.head.perf.PerfStats
import splice.head.perf.PerfTranscriptIds
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path

class PerfRowContractTest {
    @Test
    fun `recorded failures retain distinct identities and only whole counters across reads`(@TempDir dir: Path) {
        val file = dir.resolve("head-perf.jsonl")
        val stats = PerfStats(file, clock = { 100L })
        val ids = PerfTurnIds(trace = "11", request = "22")
        val meta = PerfRowMeta(
            model = "33",
            outcome = "failure:api_error",
            compact = false,
            session = "12345678",
            account = PerfAccount("44", cacheCold = false),
            failure = PerfFailure("MODEL_REFUSED", 2, "refused"),
            transcript = PerfTranscriptIds(turns = ids, sessionId = "123456789", responseMessageId = "55"),
        )
        val perf = TurnPerf { 0L }
        perf.setCount("out_tokens", 42L)
        stats.record(meta, perf.snapshot())
        assertTrue(AsyncFileIo.awaitFile(file))
        val source = PerfRowsFileSource(file)
        val row = source.window(0).rows.single()
        assertEquals(ids, row.turns)
        assertEquals("12345678", row.facts.session)
        assertEquals("123456789", row.transcript.sessionId)
        assertEquals("55", row.transcript.responseMessageId)
        assertEquals("MODEL_REFUSED", row.cause)
        assertEquals("refused", row.facts.providerMessage)
        assertEquals(true, row.facts.captured)
        assertEquals(false, row.facts.cacheCold)
        assertEquals(2L, row.fields["layers"])
        assertEquals(42L, row.fields["out_tokens"])
        assertFalse("session_id" in row.fields)
        assertEquals(row.fields, stats.tailNumeric().single())
        assertEquals(row.fields, stats.sessionTail("123456789").turns.single().counters)
        repeat(2) {
            assertEquals(row, source.projected(0) { it.complete(it.window.rows).single() })
        }
    }

    @Test
    fun `partial legacy rows read alike with and without nested extensions`(@TempDir dir: Path) {
        val file = dir.resolve("head-perf.jsonl")
        val facts = """"session":"12345678","turn_id":"21","capture":null,"compact":"bad","model":"t�rn",""" +
            """"total":-7,"huge":9223372036854775807,"not_a_counter":"82","in_tokens":null"""
        Files.writeString(file, """{"ts":1,$facts}""" + "\n" + """{"ts":2,$facts,"more":{"ts":9}}""" + "\n")
        val source = PerfRowsFileSource(file)
        val rows = source.window(0).rows
        assertEquals(listOf(1L, 2L), rows.map { it.ts })
        rows.forEach { row ->
            assertEquals("?", row.outcome)
            assertNull(row.facts.model)
            assertNull(row.facts.captured)
            assertNull(row.facts.compact)
            assertNull(row.turn)
            assertEquals("21", row.turnId)
            assertEquals(mapOf("ts" to row.ts, "total" to -7L, "huge" to Long.MAX_VALUE), row.fields)
        }
        assertEquals(rows, source.projected(0) { it.complete(it.window.rows) })
        assertEquals(rows.map { it.fields }, PerfStats(file).tailNumeric())
    }
}
