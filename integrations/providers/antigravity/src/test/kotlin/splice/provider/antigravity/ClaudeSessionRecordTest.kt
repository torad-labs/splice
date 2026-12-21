package splice.provider.antigravity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path

class ClaudeSessionRecordTest {
    @Test
    fun `the registration prefers the peer birth and never publishes a malformed kernel birth`(@TempDir root: Path) {
        val proc = Files.createDirectories(root.resolve("proc"))
        val stat = Files.createDirectory(proc.resolve("52")).resolve("stat")
        val prefix = "52 (agy) (\n) R 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21"
        fun recorded(peer: SessionPeerFacts = SessionPeerFacts()): JsonElement? {
            val facts = SessionFacts(52, "id", root.toString(), "1", "sdk-cli", null, peer)
            val record = ClaudeSessionRecord(root, facts, WallClock { 1L }, LogSink {}, proc)
            record.write(busy = false)
            return Json.parseToJsonElement(Files.readString(record.file)).jsonObject["procStart"]
        }
        Files.writeString(stat, "$prefix 678\n")
        assertEquals(JsonPrimitive("678"), recorded())
        assertEquals(JsonPrimitive("peer-start"), recorded(SessionPeerFacts(procStart = "peer-start")))
        Files.writeString(stat, "$prefix broken\n")
        assertNull(recorded())
    }
}
