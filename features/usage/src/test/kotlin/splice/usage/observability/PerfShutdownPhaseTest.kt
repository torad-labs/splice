// NEW: Dec 29, 2026 — the recorder's close waits for the reads in flight, and its wait runs out in the instant it gets its
// turn. The turn it was given has to come back, or no read of /api/perf in this process is answered again.
//
// That instant is made, not waited for: the close runs on virtual time, and the next checkpoint in line is woken after
// the close has its phase and before the close has it in hand, which is where the clock is moved past the wait.
package splice.usage.observability

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.NoPerfObserver
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfRecorder
import splice.core.util.ElapsedClock
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.observability.runtime.PerfWorkPhase
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.usage.perf.query.PerfQuerySchema
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class PerfShutdownPhaseTest {
    private val scheduler = TestCoroutineScheduler()
    private val io = StandardTestDispatcher(scheduler)

    /** Moves the clock past the close's wait whenever the checkpoint after it is woken. */
    private val pastTheWait = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            scheduler.advanceTimeBy(PRODUCER_STOP_MS + 1)
            io.dispatch(context, block)
        }
    }

    private val reading = CompletableDeferred<Unit>()
    private val answer = CompletableDeferred<Unit>()
    private var tracking: PerfConfigTracking? = null

    @AfterEach
    fun release() {
        tracking?.close()
    }

    /** A performance read as the control server serves it: it holds a query phase while it works. */
    private fun ApplicationTestBuilder.serve() = application {
        routing {
            get("/api/perf/schema") {
                val body = PerfWorkPhase.query().use {
                    reading.complete(Unit)
                    answer.await()
                    PerfQuerySchema.render().toString()
                }
                call.respondText(body)
            }
        }
    }

    private fun shutdown(directory: Path, scope: CoroutineScope): PerfTelemetryShutdown {
        val paths = StatePaths(baseOverride = directory)
        val config = ConfigService(paths, envReader = EnvReader { null })
        val history = PerfConfigHistory(paths.perfConfigurationFile)
        val identity = PerfIdentity("boot", "build", "version", "config")
        val tracked = PerfConfigTracking(config, setOf("a"), "boot", history).also { tracking = it }
        val schedule = PerfTelemetrySchedule(
            scope,
            tracked,
            PerfRecorder(identity, NoPerfObserver, ElapsedClock { 1L }, WallClock { 1L }),
            LogSink {},
            PerfCleanup(LogSink {}),
        ) { }
        return PerfTelemetryShutdown(io, schedule, config)
    }

    @Test
    fun `a close whose wait runs out as it gets its turn gives the turn back`(@TempDir directory: Path) =
        testApplication {
            serve()
            val producers = CoroutineScope(SupervisorJob() + io)
            val callers = CoroutineScope(SupervisorJob())
            var finalCheckpoint = false
            try {
                coroutineScope {
                    val inFlight = async { client.get("/api/perf/schema") }
                    reading.await()
                    val closing = callers.launch(io) {
                        shutdown(directory, producers).close(
                            {},
                            { true },
                            PerfSettle(Long.MAX_VALUE),
                            { phase -> finalCheckpoint = phase != null },
                        )
                    }
                    scheduler.runCurrent()
                    val next = callers.launch(pastTheWait, CoroutineStart.UNDISPATCHED) {
                        PerfWorkPhase.checkpoint().close()
                    }

                    answer.complete(Unit)
                    assertEquals(HttpStatusCode.OK, inFlight.await().status)
                    scheduler.advanceUntilIdle()

                    assertTrue(closing.isCompleted, "the close ends")
                    val free = PerfWorkPhase.tryCheckpoint()
                    free?.close()
                    assertNotNull(free, "the close kept the turn it was given")
                    assertTrue(next.isCompleted, "the checkpoint after it had its turn")
                    assertTrue(finalCheckpoint, "a close that got its turn writes its final checkpoint")
                }
                assertTrue("metrics" in client.get("/api/perf/schema").bodyAsText(), "a later read is answered")
            } finally {
                callers.cancel()
                producers.cancel()
            }
        }
}
