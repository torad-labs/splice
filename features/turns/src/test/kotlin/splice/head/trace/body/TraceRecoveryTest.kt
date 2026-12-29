package splice.head.trace.body

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.head.trace.TraceAsk
import splice.head.trace.TraceRows
import splice.head.trace.TraceView
import java.nio.file.Files
import java.nio.file.Path

private const val RECOVERY_HEAD = "synthetic"
private const val RECOVERY_DAY = "synthetic-2026-09-18.jsonl"

class TraceRecoveryTest {
    @Test
    fun `a missing pack leaves legacy bodies and selected record metadata available`(@TempDir dir: Path) {
        val day = dir.resolve(RECOVERY_DAY)
        val old = record("legacy", "synthetic legacy").toString() + "\n"
        val bodies = TraceBodies(heap = splice.head.syntheticHeapBudget())
        val packed = bodies.encode(record("packed", "synthetic packed"), day)
        Files.write(day, old.toByteArray() + packed)
        Files.delete(dir.resolve("$RECOVERY_DAY.bodies2"))

        val turns = TraceRows(heap = splice.head.syntheticHeapBudget()).turns(dir, RECOVERY_HEAD, TraceAsk(last = 2))
        assertEquals(listOf("legacy", "packed"), turns.map { it.id })
        assertEquals(
            "synthetic legacy",
            turns.first().turn?.getValue("client")?.jsonObject?.get("body")?.jsonPrimitive?.content,
        )
        val client = turns.last().turn?.getValue("client")?.jsonObject
        assertEquals("true", client?.get("body")?.jsonObject?.get("unavailable")?.jsonPrimitive?.content)
        assertTrue(turns.last().turn?.get("model") != null, "the selected record's metadata survives body loss")
        val output = StringBuilder()
        TraceView(TerminalOutput { output.appendLine(it) }).printTurn(RECOVERY_HEAD, turns.last())
        assertTrue(output.contains("[trace body unavailable]"), output.toString())
    }

    @Test
    fun `a corrupt incarnation header lets new appends proceed without substituting old bodies`(@TempDir dir: Path) {
        val day = dir.resolve(RECOVERY_DAY)
        val bodies = TraceBodies(heap = splice.head.syntheticHeapBudget())
        val first = bodies.encode(record("first", "synthetic first"), day)
        val pack = dir.resolve("$RECOVERY_DAY.bodies2")
        val bytes = Files.readAllBytes(pack)
        bytes[0] = 0
        Files.write(pack, bytes)
        val later = bodies.encode(record("later", "synthetic later"), day)
        Files.write(day, first + later)
        val read = TraceRows(heap = splice.head.syntheticHeapBudget()).read(dir, RECOVERY_HEAD, TraceAsk(last = 2))
        assertEquals(1, read.unavailableRecords)
        assertEquals(
            "true",
            read.turns.first().turn?.get("client")?.jsonObject?.get("body")?.jsonObject
                ?.get("unavailable")?.jsonPrimitive?.content,
        )
        assertEquals(
            "synthetic later",
            read.turns.last().turn?.get("client")?.jsonObject?.get("body")?.jsonPrimitive?.content,
        )
    }

    private fun record(id: String, body: String): JsonObject = buildJsonObject {
        put("kind", "turn")
        put("turn", id)
        put("ts", 1_789_725_600_000L)
        put("head", RECOVERY_HEAD)
        put("model", "m")
        put("client", buildJsonObject { put("body", body) })
    }
}
