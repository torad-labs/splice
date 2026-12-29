package splice.observability.export

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.observation.PerfTotalsSource
import splice.observability.runtime.PerfWorkPhase
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ExportCheckpointAdmissionTest {
    /**
     * Dec 17, 2026: a sample that met a checkpoint was skipped, every later sample met the same checkpoint, and the
     * live scrape answered 503 stale from 25 minutes after start. A sample that meets a checkpoint now waits for it.
     */
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a sample that meets a checkpoint waits for it and the scrape becomes ready`() {
        val checkpoint = requireNotNull(PerfWorkPhase.tryCheckpoint())
        val otherWorkers = exportWorkers().keys
        val exports = PerfExports(
            PerfExportConfig(prometheus = true),
            ExportFixtures.identity,
            PerfTotalsSource { ExportFixtures.snapshot(count = 3) },
        )
        try {
            // The first sample starts at once, finds the checkpoint holding the phase, and waits for it.
            assertTrue(
                awaitUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(3)) {
                    (exportWorkers() - otherWorkers).values.any { frames ->
                        frames.any { it.methodName == PerfWorkPhase::awaitExportWork.name }
                    }
                },
                "the first sample did not wait for the checkpoint",
            )
            exports.scrape().use { assertEquals("unsampled", it.state) }
            checkpoint.close()
            // Well before the next five-second sample.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            assertTrue(
                awaitUntil(deadline) { exports.scrape().use { it.available } },
                "the scrape was not ready after the checkpoint released the phase",
            )
        } finally {
            checkpoint.close()
            exports.close()
        }
    }

    @Test
    fun `an explicit flush waits for the checkpoint that holds the phase`() {
        PerfExports(
            PerfExportConfig(prometheus = true),
            ExportFixtures.identity,
            PerfTotalsSource { ExportFixtures.snapshot(count = 3) },
        ).use { exports ->
            assertTrue(exports.flush())
            requireNotNull(PerfWorkPhase.tryCheckpoint()).use { checkpoint ->
                val flushed = CompletableFuture.supplyAsync { exports.flush() }
                assertThrows(TimeoutException::class.java) { flushed.get(250, TimeUnit.MILLISECONDS) }
                checkpoint.close()
                assertTrue(flushed.get(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `final export reports incomplete while checkpoint owns phase`() {
        val requests = ConcurrentLinkedQueue<String>()
        val collector = collector(requests)
        collector.start()
        val checkpoint = requireNotNull(PerfWorkPhase.tryCheckpoint())
        val exports = PerfExports(
            PerfExportConfig(
                endpoint = "http://127.0.0.1:${collector.address.port}",
                signals = setOf("metrics"),
            ),
            ExportFixtures.identity,
            PerfTotalsSource { ExportFixtures.snapshot() },
        )
        try {
            assertFalse(exports.closeAndFlushWithin(250))
            assertTrue(requests.isEmpty())
            checkpoint.close()
            awaitFinalized(exports)
            assertTrue(requests.isEmpty())
            ExportStatusRead(exports).use { status ->
                assertTrue(status.value.getValue("closed").jsonPrimitive.boolean)
                assertTrue(status.value.getValue("worker_finalized").jsonPrimitive.boolean)
            }
        } finally {
            exports.close()
            checkpoint.close()
            collector.stop(0)
        }
    }

    @Test
    fun `expired finalizer stays queued behind active export and skips another source sample`() {
        val sampleStarted = CountDownLatch(1)
        val releaseSample = CountDownLatch(1)
        val requests = ConcurrentLinkedQueue<String>()
        val collector = collector(requests)
        collector.start()
        val sourceSnapshot = AtomicReference(ExportFixtures.snapshot(count = 3))
        val firstSample = AtomicBoolean()
        val exports = PerfExports(
            PerfExportConfig(
                endpoint = "http://127.0.0.1:${collector.address.port}",
                signals = setOf("metrics"),
            ),
            ExportFixtures.identity,
            PerfTotalsSource {
                val selected = sourceSnapshot.get()
                if (firstSample.compareAndSet(false, true)) {
                    sampleStarted.countDown()
                    releaseSample.await(5, TimeUnit.SECONDS)
                }
                selected
            },
        )
        try {
            assertTrue(sampleStarted.await(1, TimeUnit.SECONDS))
            assertFalse(exports.closeAndFlushWithin(0))
            ExportStatusRead(exports).use { status ->
                assertFalse(status.value.getValue("worker_finalized").jsonPrimitive.boolean)
            }
            sourceSnapshot.set(ExportFixtures.snapshot(count = 9))
            releaseSample.countDown()
            awaitFinalized(exports)
            assertEquals(listOf("/v1/metrics"), requests.toList())
        } finally {
            releaseSample.countDown()
            exports.close()
            collector.stop(0)
        }
    }

    private fun collector(requests: MutableCollection<String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                requests += exchange.requestURI.path
                exchange.responseHeaders.set("Content-Type", "application/x-protobuf")
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
        }

    private fun awaitFinalized(exports: PerfExports) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val finalized = awaitUntil(deadline) {
            ExportStatusRead(exports).use { status ->
                status.value.getValue("worker_finalized").jsonPrimitive.boolean
            }
        }
        assertTrue(
            finalized,
            "worker_finalized did not become true before the deadline",
        )
    }

    private fun exportWorkers(): Map<Thread, Array<StackTraceElement>> =
        Thread.getAllStackTraces().filterKeys { it.name == "splice-telemetry-export" }

    private inline fun awaitUntil(deadlineNanos: Long, condition: () -> Boolean): Boolean {
        while (true) {
            if (System.nanoTime() >= deadlineNanos) return false
            if (condition()) return System.nanoTime() < deadlineNanos
            Thread.yield()
        }
    }
}
