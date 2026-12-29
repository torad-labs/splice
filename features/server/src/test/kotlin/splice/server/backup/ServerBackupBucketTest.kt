// Backups to a bucket (docs/specs/server-mode.md, F14) where a ledger or a stop is out of the ordinary: a line longer
// than a segment is still stored once and restores whole, a file that ends in such a line with no end is said so
// instead of carried whole in every snapshot, and a stop lets the snapshot being written finish.
package splice.server.backup

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.server.routes.ServerAnswer
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

internal class ServerBackupBucketTest {
    @TempDir lateinit var work: Path

    private val state: Path get() = work.resolve("state")
    private val ledger: Path get() = state.resolve("ledger.jsonl")
    private val bucket = MemoryBucket()
    private val env = EnvReader { name -> mapOf("K" to "access", "S" to "secret")[name] }

    /** Each wait the schedule asked for; none of them ends, so the one snapshot of a test is the first. */
    private val waits = Channel<Long>(Channel.UNLIMITED)
    private val clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC)
    private val ticker = Ticker { every ->
        waits.send(every)
        awaitCancellation()
    }
    private val run = BackupRun(Dispatchers.IO, clock, ProcessWaiter(), LogSink {}, ticker)

    @BeforeEach
    fun folder() {
        Files.createDirectories(state)
    }

    @AfterEach
    fun stop() {
        bucket.close()
    }

    private fun store(folder: Path = state) = ServerBackupStore(bucket.config, folder, run)

    /** Opens [store] and waits out the snapshot it takes at once. */
    private suspend fun firstSnapshot(store: ServerBackupStore) {
        store.open(env)
        withTimeout(WAIT_MS) { waits.receive() }
    }

    @Test
    fun `a ledger line longer than a segment is stored once as a segment, and restores whole`() = runBlocking {
        Files.write(ledger, listOf("""{"row":"${"x".repeat(LONG_LINE_BYTES)}"}""", """{"row":"after"}"""))
        val store = store()
        firstSnapshot(store)
        store.close()

        val latest = checkNotNull(bucket.kept(LATEST_SNAPSHOT_KEY)) { "no snapshot was put" }
        assertTrue(latest.size < LONG_LINE_BYTES / 8, "the snapshot carries the long line itself: ${latest.size} bytes")
        assertEquals(1, bucket.keys().count { "/segments/" in it })

        val fresh = work.resolve("fresh")
        store(fresh).restoreIfEmpty(env)
        assertEquals(-1L, Files.mismatch(ledger, fresh.resolve("ledger.jsonl")))
    }

    @Test
    fun `a ledger that ends in more than a segment with no line end is said so, and no snapshot carries it`() =
        runBlocking {
            Files.writeString(ledger, "x".repeat(LONG_LINE_BYTES))
            val store = store()
            firstSnapshot(store)

            val refused = assertInstanceOf(ServerAnswer.Refused::class.java, store.now())
            store.close()

            assertEquals(502, refused.status.value)
            assertTrue("ledger.jsonl" in refused.why && "no line end" in refused.why, refused.why)
            assertNull(bucket.kept(LATEST_SNAPSHOT_KEY))
        }

    @Test
    fun `a stop while a scheduled snapshot is being written lets it finish`() = runBlocking {
        Files.writeString(state.resolve("keys.json"), """{"keys":[]}""")
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        bucket.asPutArrives = Consumer { key ->
            if (key != LATEST_SNAPSHOT_KEY) {
                arrived.countDown()
                release.await()
            }
        }
        val store = store()
        store.open(env)
        assertTrue(arrived.await(WAIT_MS, TimeUnit.MILLISECONDS), "the hour's snapshot was never put")

        // Runs the stop on this thread until it waits for the schedule to end: the stop is asked before the put ends.
        val stopping = async(start = CoroutineStart.UNDISPATCHED) { store.close() }
        release.countDown()
        withTimeout(WAIT_MS) { stopping.await() }

        assertNotNull(bucket.kept(LATEST_SNAPSHOT_KEY), "the snapshot was cut off between its hour's file and latest")
    }
}

// More than one segment of 8 MiB.
private const val LONG_LINE_BYTES = 9 * 1024 * 1024

private const val WAIT_MS = 10_000L
