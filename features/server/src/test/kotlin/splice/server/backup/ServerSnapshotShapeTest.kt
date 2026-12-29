// Which snapshots a restore accepts (docs/specs/server-mode.md, F14): one this Splice cannot read whole is refused
// before any state file is touched, and both versions it writes or wrote restore.
package splice.server.backup

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerBackup
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.upstream.codemode.ProcessWaiter
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

internal class ServerSnapshotShapeTest {
    @TempDir lateinit var work: Path

    private val clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC)
    private val run = BackupRun(Dispatchers.IO, clock, ProcessWaiter(), LogSink {})
    private val env = EnvReader { name -> mapOf("K" to "access", "S" to "secret")[name] }

    /** What the bucket holds as its newest snapshot. */
    private val latest = AtomicReference("")
    private val bucket: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val bytes = latest.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @AfterEach
    fun stopBucket() {
        bucket.stop(0)
    }

    private fun restore(disk: Path) {
        val config = ServerBackup(
            to = "s3://team-state/prod",
            endpoint = "http://127.0.0.1:${bucket.address.port}",
            region = "us-east-1",
            pathStyle = true,
            accessKeyEnv = "K",
            secretKeyEnv = "S",
        )
        ServerBackupStore(config, disk, run).restoreIfEmpty(env)
    }

    /** A disk a restore stopped on after it wrote [rows] of the ledger. */
    private fun interruptedDisk(name: String, rows: String): Path {
        val disk = Files.createDirectories(work.resolve(name))
        Files.writeString(disk.resolve(RESTORE_IN_PROGRESS_MARKER), TAKEN_AT)
        Files.writeString(disk.resolve(LEDGER), rows)
        return disk
    }

    @Test
    fun `a snapshot naming a ledger's segments without the text after them is refused and the ledger is kept`() {
        val disk = interruptedDisk("cut", "{\"row\":1}\n")
        latest.set(
            """{"version":2,"taken_at":"$TAKEN_AT","files":{"keys.json":"{}"},"segments":{"$LEDGER":["abc"]}}""",
        )

        val refused = assertThrows(IllegalStateException::class.java) { restore(disk) }

        assertTrue("without the text after them" in refused.message.orEmpty(), refused.message)
        assertEquals("{\"row\":1}\n", Files.readString(disk.resolve(LEDGER)))
        assertTrue(Files.exists(disk.resolve(RESTORE_IN_PROGRESS_MARKER)), "the restore is no longer marked unfinished")
        assertFalse(Files.exists(disk.resolve("keys.json")), "a state file was written from a refused snapshot")
    }

    @Test
    fun `a snapshot of a version this Splice does not read is refused before any state file is written`() {
        val disk = interruptedDisk("newer", "{\"row\":1}\n")
        latest.set("""{"version":3,"taken_at":"$TAKEN_AT","files":{"keys.json":"{}"}}""")

        val refused = assertThrows(IllegalStateException::class.java) { restore(disk) }

        assertTrue("version 3" in refused.message.orEmpty(), refused.message)
        assertEquals("{\"row\":1}\n", Files.readString(disk.resolve(LEDGER)))
        assertTrue(Files.exists(disk.resolve(RESTORE_IN_PROGRESS_MARKER)), "the restore is no longer marked unfinished")
        assertFalse(Files.exists(disk.resolve("keys.json")), "a state file was written from a refused snapshot")
    }

    @Test
    fun `a version 1 snapshot of plain files restores each of them`() {
        val disk = work.resolve("plain")
        latest.set(
            """{"version":1,"taken_at":"$TAKEN_AT","files":{"keys.json":"{\"keys\":[]}","$LEDGER":"{\"row\":7}\n"}}""",
        )

        restore(disk)

        assertEquals("{\"keys\":[]}", Files.readString(disk.resolve("keys.json")))
        assertEquals("{\"row\":7}\n", Files.readString(disk.resolve(LEDGER)))
        assertFalse(Files.exists(disk.resolve(RESTORE_IN_PROGRESS_MARKER)))
    }
}

private const val TAKEN_AT = "2026-11-15T11:00:00Z"
private const val LEDGER = "ledger.jsonl"
