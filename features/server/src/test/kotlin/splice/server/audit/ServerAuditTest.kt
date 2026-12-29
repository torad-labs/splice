// The admin audit log (docs/specs/server-mode.md, F16) never discards an action, however large its file grows.
package splice.server.audit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.JsonlSink
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

internal class ServerAuditTest {
    @TempDir lateinit var folder: Path

    @Test
    fun `an audit log past the usual size cap keeps every action in its one file`(): Unit = runBlocking {
        val file = folder.resolve("audit.jsonl")
        val earlier = """{"ts":"2026-01-01T00:00:00Z","actor":"control","action":"key.create","target":"bob"}"""
        Files.writeString(file, "$earlier\n")
        // Then one empty stretch, to the last byte the usual cap allows.
        RandomAccessFile(file.toFile(), "rw").use {
            it.seek(JsonlSink.DEFAULT_MAX_BYTES - 1)
            it.write('\n'.code)
        }

        ServerAudit(file, Dispatchers.IO).record("control", "key.revoke", "ann@team.example")

        assertFalse(Files.exists(folder.resolve("audit.jsonl.1")), "the log was rolled aside")
        assertEquals(earlier, Files.newBufferedReader(file).use { it.readLine() })
        val added = RandomAccessFile(file.toFile(), "r").use {
            it.seek(JsonlSink.DEFAULT_MAX_BYTES)
            ByteArray((it.length() - it.filePointer).toInt()).also(it::readFully).decodeToString()
        }
        val row = Json.parseToJsonElement(added).jsonObject
        assertEquals("key.revoke", row.getValue("action").jsonPrimitive.content)
        assertEquals("ann@team.example", row.getValue("target").jsonPrimitive.content)
    }
}
