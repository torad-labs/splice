// When scheduled snapshots are taken and what they upload (docs/specs/server-mode.md, F14): the newest snapshot's age
// decides the first one, so restarts put none off, and a ledger's settled lines are uploaded once, however long it is.
package splice.server.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerBackup
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.server.routes.ServerAnswer
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.BasicFileAttributes
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

internal class ServerBackupScheduleTest {
    @TempDir lateinit var work: Path

    private val state: Path get() = work.resolve("state")
    private val backups: Path get() = work.resolve("backups")
    private val latest: Path get() = backups.resolve(LATEST_SNAPSHOT_KEY)
    private val noEnv = EnvReader { null }

    /** Each wait the schedule asked for, in milliseconds; none of them ends. */
    private val waits = Channel<Long>(Channel.UNLIMITED)
    private val clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC)
    private val ticker = Ticker { every ->
        waits.send(every)
        awaitCancellation()
    }
    private val run = BackupRun(Dispatchers.IO, clock, ProcessWaiter(), LogSink {}, ticker)

    @BeforeEach
    fun folders() {
        Files.createDirectories(state)
        Files.createDirectories(latest.parent)
        Files.writeString(state.resolve("keys.json"), """{"keys":[]}""")
    }

    private fun store(folder: Path = state) =
        ServerBackupStore(ServerBackup(to = "file://$backups", every = "1h"), folder, run)

    private fun snapshotTakenAt(at: String) {
        Files.write(latest, ServerSnapshotCodec().encode(at, emptyMap()))
    }

    private suspend fun nextWait(): Long = withTimeout(WAIT_MS) { waits.receive() }

    private fun takenAt(): String = ServerSnapshotCodec().decode(Files.readAllBytes(latest)).takenAt

    @Test
    fun `a server that starts with its newest snapshot an interval old takes one at once`() = runBlocking {
        snapshotTakenAt("2026-11-15T11:00:00Z")
        val store = store()
        store.open(noEnv)
        assertEquals(3_600_000L, nextWait())
        assertEquals("2026-11-15T12:00:00Z", takenAt())
        store.close()
    }

    @Test
    fun `a server that starts with no snapshot takes one at once`() = runBlocking {
        val store = store()
        store.open(noEnv)
        assertEquals(3_600_000L, nextWait())
        assertEquals("2026-11-15T12:00:00Z", takenAt())
        store.close()
    }

    @Test
    fun `a server that starts with a newer snapshot waits out the rest of its interval`() = runBlocking {
        snapshotTakenAt("2026-11-15T11:45:00Z")
        val store = store()
        store.open(noEnv)
        assertEquals(2_700_000L, nextWait())
        assertEquals("2026-11-15T11:45:00Z", takenAt())
        store.close()
    }

    @Test
    fun `a long ledger's settled lines are uploaded once, and restore whole with the lines after them`() = runBlocking {
        val ledger = state.resolve("ledger.jsonl")
        Files.write(ledger, rows(LONG_LEDGER_ROWS))
        val first = store()
        first.open(noEnv)
        nextWait()
        val segment = Files.list(backups.resolve("splice-state/segments")).use { it.toList() }.single()
        val stored = fileKey(segment)
        assertTrue(Files.size(latest) < Files.size(ledger) / 2, "the snapshot carries the whole ledger again")

        Files.writeString(ledger, "{\"row\":\"later\"}\n", APPEND)
        assertInstanceOf(ServerAnswer.Done::class.java, first.now())
        first.close()
        val restarted = store()
        restarted.open(noEnv)
        nextWait()
        assertInstanceOf(ServerAnswer.Done::class.java, restarted.now())
        restarted.close()
        assertEquals(stored, fileKey(segment), "a stored segment was uploaded again")

        val fresh = work.resolve("fresh")
        store(fresh).restoreIfEmpty(noEnv)
        assertEquals(-1L, Files.mismatch(ledger, fresh.resolve("ledger.jsonl")))

        Files.writeString(segment, "{}\n")
        val refused = assertThrows(IllegalStateException::class.java) {
            store(work.resolve("fresh-again")).restoreIfEmpty(noEnv)
        }
        assertTrue("refusing to start empty" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `a restore stopped inside a long ledger keeps the segments it wrote, and the next start restores it whole`() =
        runBlocking {
            val ledger = state.resolve("ledger.jsonl")
            Files.write(ledger, rows(2 * LONG_LEDGER_ROWS))
            val store = store()
            store.open(noEnv)
            nextWait()
            store.close()
            val named = ServerSnapshotCodec().decode(Files.readAllBytes(latest)).segments.getValue("ledger.jsonl")
            val (first, second) = named.map { backups.resolve(SegmentKey(it).path) }
            val away = Files.move(second, work.resolve("away.jsonl"))

            val fresh = work.resolve("fresh")
            assertThrows(IllegalStateException::class.java) { store(fresh).restoreIfEmpty(noEnv) }
            assertEquals(-1L, Files.mismatch(first, fresh.resolve("ledger.jsonl")))
            assertTrue(Files.exists(fresh.resolve(RESTORE_IN_PROGRESS_MARKER)))

            Files.move(away, second)
            store(fresh).restoreIfEmpty(noEnv)
            assertEquals(-1L, Files.mismatch(ledger, fresh.resolve("ledger.jsonl")))
            assertFalse(Files.exists(fresh.resolve(RESTORE_IN_PROGRESS_MARKER)))
        }

    /** [count] ledger lines of about a kilobyte each. */
    private fun rows(count: Int): List<String> =
        List(count) { """{"row":$it,"person":"δοκιμή${"x".repeat(1_000)}"}""" }

    /** Which file this is: a file written again is another one, since every write replaces it whole. */
    private fun fileKey(file: Path): Any? = Files.readAttributes(file, BasicFileAttributes::class.java).fileKey()
}

// About 10 MiB of rows: one segment of 8, and what follows it.
private const val LONG_LEDGER_ROWS = 10_000

private const val WAIT_MS = 10_000L
