package splice.usage.sources.observability

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.NoPerfObserver
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfRecorder
import splice.core.perf.observation.PerfScope
import splice.core.util.ElapsedClock
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.observability.runtime.PerfWorkPhase
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.usage.observability.PerfCleanup
import splice.usage.observability.PerfCollection
import splice.usage.observability.PerfConfigHistory
import splice.usage.sources.PerfSourceFiles
import java.io.IOException
import java.nio.file.Path

/** What the recorder keeps when the disk fails under one checkpoint and answers again for the next. */
class PerfHistoryRecoveryTest {
    @Test
    fun `a minute whose checkpoint broke off while listing history is written by the next one`(@TempDir root: Path) {
        val faults = object : DiskFaults() {
            var failing = true

            override fun listing(folder: Path) {
                if (failing && folder.fileName.toString() == "perf-aggregates") throw IOException("disk went away")
            }
        }
        RecordedMinute(FaultyDisk(faults).path(root)).use { recorded ->
            recorded.checkpoint()
            faults.failing = false
            recorded.checkpoint()

            assertEquals("2.0", recorded.threads(), "the minute was never offered again")
        }
    }

    @Test
    fun `a history lock the disk refuses leaves no file open and the next checkpoint is written`(@TempDir root: Path) {
        val faults = object : DiskFaults() {
            var failing = true

            override fun locking(file: Path) {
                if (failing && file.fileName.toString() == "history.lock") throw IOException("no locks available")
            }
        }
        val disk = FaultyDisk(faults)
        RecordedMinute(disk.path(root)).use { recorded ->
            recorded.checkpoint()
            val held = disk.openFiles.filter { it.fileName.toString() == "history.lock" }
            assertEquals(emptyList<Path>(), held, "lock files left open")
            faults.failing = false
            recorded.checkpoint()

            assertEquals("2.0", recorded.threads())
        }
    }
}

/** The daemon's own collector over [root], holding one minute with one reading of the thread count. */
private class RecordedMinute(root: Path) : AutoCloseable {
    private val paths = StatePaths(baseOverride = root)
    private val clock = WallClock { MINUTE }
    private val elapsed = ElapsedClock { MINUTE }
    private val identity = PerfIdentity("boot", "build", "1", "config")
    private val config = PerfConfigHistory(paths.perfConfigurationFile)
    private val collection = PerfCollection(paths, identity, emptySet(), PerfSourceFiles(paths), true, clock, elapsed)

    init {
        collection.start()
        val recorder = PerfRecorder(identity, collection.fanout(NoPerfObserver), elapsed, clock)
        val reading = mapOf("runtime_threads" to 2.0)
        assertTrue(recorder.emit(PerfScope(head = "test"), PerfEventKind.RUNTIME, reading))
    }

    fun checkpoint() {
        requireNotNull(PerfWorkPhase.tryCheckpoint()).use { collection.checkpoint(it) }
        // False once a write has failed, but only after every write queued before it has ended.
        AsyncFileIo.awaitFile(paths.perfAggregatesDir.resolve("checkpoint.json"))
    }

    /** The last thread count `/api/perf/summary` finds in the written history, or null when it finds none. */
    fun threads(): String? {
        val route = PerfQueryRoute(PerfStores(history = collection.sources(config).history()), 2 * MINUTE)
        val reply = route.ask("/api/perf/summary?contract=1&source=history&from=$MINUTE&until=${2 * MINUTE}")
        return JsonScalars.str(reply.getValue("gauges").jsonObject["runtime_threads"]?.jsonObject, "last")
    }

    override fun close() {
        collection.closePersistence(PerfCleanup(LogSink {}))
        collection.close()
        config.close()
    }
}

private const val MINUTE = 60_000L
