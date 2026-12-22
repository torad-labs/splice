package splice.app.instrumentation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfScope
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.alerts.AlertStore
import splice.usage.observability.PerfTelemetry
import splice.usage.sources.PerfSourceFiles
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PerfHandoverCloseTest {
    @Test
    fun `a stuck disk does not hold up a hand-over, and what was recorded is saved after it`(
        @TempDir directory: Path,
    ) {
        val retiring = telemetry(directory)
        retiring.start()
        val from = System.currentTimeMillis()
        val used = mapOf("runtime_threads" to 7.0)
        assertTrue(retiring.recorder.emit(PerfScope(head = "one"), PerfEventKind.RUNTIME, used))
        val stuck = CountDownLatch(1)
        val writing = CountDownLatch(1)
        assertTrue(
            AsyncFileIo.submit {
                writing.countDown()
                stuck.await()
            },
        )
        writing.await()
        val began = System.nanoTime()
        try {
            runBlocking { retiring.close(settleMs = 200) }
        } finally {
            stuck.countDown()
        }
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        assertTrue(tookMs < 4_000, "the hand-over waited $tookMs ms for the disk")

        val saved = StatePaths(baseOverride = directory).perfAggregatesDir.resolve("checkpoint.json")
        assertTrue(AsyncFileIo.awaitFile(saved), "the queued records were lost")
        val next = telemetry(directory)
        next.start()
        try {
            val kept = checkNotNull(next.sources.history()).read(from - 60_000L, System.currentTimeMillis() + 60_000L)
            try {
                val threads = kept.snapshots.flatMap { it.points }.filter { it.metric == "runtime_threads" }
                assertTrue(threads.isNotEmpty(), "the retiring daemon's last minute is missing: ${kept.coverage}")
            } finally {
                PerfWorkBudget.release(kept)
            }
        } finally {
            runBlocking { next.close() }
        }
    }

    private fun telemetry(directory: Path): PerfTelemetry {
        val paths = StatePaths(baseOverride = directory)
        return PerfTelemetry(
            ConfigService(paths, envReader = EnvReader { null }),
            setOf("one"),
            PerfSourceFiles(paths),
            AlertStore(directory.resolve("alerts.json")),
            LogSink {},
        )
    }
}
