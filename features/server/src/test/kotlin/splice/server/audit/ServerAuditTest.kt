// The admin audit log (docs/specs/server-mode.md, F16) never discards an action, however large its file grows.
package splice.server.audit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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
        RandomAccessFile(file.toFile(), "rw").use { it.setLength(JsonlSink.DEFAULT_MAX_BYTES) }

        ServerAudit(file, Dispatchers.IO).record("control", "key.revoke", "ann@team.example")

        assertFalse(Files.exists(folder.resolve("audit.jsonl.1")), "the log was rolled aside")
        assertTrue(Files.size(file) > JsonlSink.DEFAULT_MAX_BYTES)
    }
}
