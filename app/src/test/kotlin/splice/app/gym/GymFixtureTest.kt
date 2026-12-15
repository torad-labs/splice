package splice.app.gym

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.JsonScalars
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class GymFixtureTest {
    @Test
    fun `two client sends and two kinds of internal retry have different joins`() {
        checkFixture("native-429-retry", listOf("429", "200"), 2)
        checkFixture("native-failover", listOf("null", "200"), 1)
        checkFixture("transformed-429-retry", listOf("429", "200"), 1)
    }

    private fun checkFixture(name: String, statuses: List<String>, requests: Int) {
        val folder = Path.of("docs/specs/fixtures")
        val base = if (Files.isDirectory(folder)) folder else Path.of("..").resolve(folder)
        val path = base.resolve("splice.gym-requests.v1.$name.synthetic.jsonl")
        val rows = GymDecoder.read(Files.readString(path))
        val starts = rows.filter { it.text("kind") == "request" }
        val sends = rows.filter { it.text("kind") == "upstream" }
        val ends = rows.filter { it.text("kind") == "turn_complete" }
        assertEquals(requests, starts.size)
        assertEquals(requests, starts.map { it.text("turn_id") }.distinct().size)
        assertEquals(requests, starts.map { it.text("request_id") }.distinct().size)
        assertEquals(statuses, sends.map { it["status"].toString() })
        assertEquals("complete", rows.last().text("coverage"))
        assertEquals(requests.toString(), rows.last()["request_count"].toString())
        assertEquals("2", rows.last()["upstream_count"].toString())
        assertEquals(requests.toString(), rows.last()["turn_count"].toString())
        assertEquals(requests, ends.size)
        starts.forEachIndexed { index, start ->
            val group = rows.filter { it["request_id"] == start["request_id"] }
            assertEquals("1", start["decision"].toString())
            assertEquals((index + 1).toString(), start["attempt"].toString())
            assertEquals(start, group.first())
            assertEquals(ends[index], group.last())
            for (field in physical) assertTrue(group.all { it[field] == start[field] })
            group.drop(1).dropLast(1).forEachIndexed { number, send ->
                assertEquals("http", send.text("transport"))
                assertEquals((number + 1).toString(), send["upstream_attempt"].toString())
            }
        }
        if (requests == 2) {
            assertEquals("error", ends.first().text("outcome"))
            assertEquals(JsonNull, ends.first()["usage"])
        }
        assertEquals("ok", ends.last().text("outcome"))
        assertEquals("8", ends.last().getValue("usage").jsonObject["input"].toString())
    }
}

private val physical = setOf("decision", "attempt", "request_id", "turn_id")
internal fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

internal object GymDecoder {
    private val shared = setOf("schema", "run_id", "episode_id", "producer_epoch", "event_id", "seq", "kind")
    private val totals = setOf("request_count", "upstream_count", "turn_count")
    private val usage = setOf("input", "output", "cacheRead", "cacheWrite")
    private val specific = mapOf(
        "request" to physical,
        "upstream" to physical + setOf("upstream_attempt", "transport", "status", "elapsed_ms"),
        "turn_complete" to physical + setOf("outcome", "usage"),
        "terminal" to totals + setOf("last_seq", "coverage"),
    )

    fun read(text: String): List<JsonObject> {
        assertTrue(text.endsWith("\n"))
        val rows = text.removeSuffix("\n").split('\n').map { line ->
            assertTrue(line.encodeToByteArray().size + 1 <= 16_384)
            checkNotNull(JsonScalars.strictObjectOrNull(Json, line)).also(::fields)
        }
        assertTrue(rows.size in 1..262_144)
        for (key in listOf("run_id", "episode_id", "producer_epoch")) {
            assertEquals(1, rows.map { it[key] }.distinct().size)
        }
        assertEquals(rows.size, rows.map { it["event_id"] }.distinct().size)
        assertEquals("terminal", rows.last().text("kind"))
        assertEquals(1, rows.count { it.text("kind") == "terminal" })
        assertEquals(rows.last()["seq"], rows.last()["last_seq"])
        if (rows.last().text("coverage") == "complete") {
            assertEquals((1..rows.size).toList(), rows.map { it.text("seq").toInt() })
        }
        return rows
    }

    private fun fields(row: JsonObject) {
        assertEquals("splice.gym-requests.v1", row.text("schema"))
        val kind = row.text("kind")
        assertEquals(shared + specific.getValue(kind), row.keys)
        for (key in row.keys.filter { it.endsWith("_id") || it == "producer_epoch" }) {
            val id = UUID.fromString(row.text(key))
            assertTrue(row.getValue(key).jsonPrimitive.isString)
            assertEquals(id.toString(), row.text(key))
            assertEquals(4, id.version())
            assertEquals(2, id.variant())
        }
        number(row, "seq", 1, 262_144)
        if (kind == "terminal") {
            totals.forEach { number(row, it) }
            assertTrue(row.text("coverage") in setOf("complete", "lost", "interrupted", "unsupported", "revoked"))
        } else {
            number(row, "decision", 1, 4096)
            number(row, "attempt", 1, 4)
            details(kind, row)
        }
    }

    private fun details(kind: String, row: JsonObject) {
        if (kind == "upstream") {
            number(row, "upstream_attempt", 1, 262_141)
            number(row, "elapsed_ms")
            assertTrue(row.text("transport") in setOf("http", "ws"))
            if (row.text("transport") == "ws") assertEquals(JsonNull, row["status"])
            if (row["status"] != JsonNull) number(row, "status", 100, 599)
        }
        if (kind == "turn_complete") {
            assertTrue(row.text("outcome") in setOf("ok", "stopped", "error", "empty"))
            val bill = row.getValue("usage")
            if (bill != JsonNull) {
                assertEquals(usage, bill.jsonObject.keys)
                usage.forEach { number(bill.jsonObject, it) }
            }
        }
    }

    private fun number(row: JsonObject, key: String, min: Long = 0L, max: Long = 9_007_199_254_740_991L) {
        assertFalse(row.getValue(key).jsonPrimitive.isString)
        assertTrue(row.text(key).toLong() in min..max)
    }
}
