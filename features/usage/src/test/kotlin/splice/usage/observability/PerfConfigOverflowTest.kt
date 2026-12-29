// NEW: Dec 29, 2026 — more settings changes than the recorder can queue before its worker runs, read back the way the
// console reads them. The changes it did queue keep their own times; only what came after them is unknown.
package splice.usage.observability

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.EffectiveConfigObservation
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.query.PerfConfigProvenance
import splice.usage.perf.query.PerfQueryHttp
import splice.usage.perf.query.PerfQueryService
import splice.usage.perf.query.PerfQuerySources
import java.nio.file.Path

private const val HEAD = "a"

// The recorder queues eight changes between two runs of its worker.
private const val QUEUED = 8

class PerfConfigOverflowTest {
    @TempDir
    lateinit var tmp: Path

    private val paths by lazy { StatePaths(baseOverride = tmp) }
    private val config by lazy { ConfigService(paths, envReader = EnvReader { null }) }

    /** Past every change a test makes, so each read covers them all. */
    private val horizon = System.currentTimeMillis() + 60_000L
    private var asked = 0

    private data class Interval(val fromMs: Long, val revision: String?)

    /** The summary route as the control server mounts it, over what [tracking] recorded. */
    private fun recorded(block: suspend ApplicationTestBuilder.(PerfConfigTracking) -> Unit) = testApplication {
        val history = PerfConfigHistory(paths.perfConfigurationFile)
        val sources = object : PerfQuerySources {
            override fun heads(): Set<String> = setOf(HEAD)
            override fun rows(head: String): PerfRowsSource? = null
            override fun provenance(): PerfConfigProvenance = history
        }
        PerfConfigTracking(config, setOf(HEAD), "test-boot", history).use { tracking ->
            PerfQueryService(sources, clock = WallClock { horizon }).use { query ->
                application {
                    routing {
                        get("/api/perf/summary") {
                            val parameters = call.request.queryParameters.entries()
                                .associate { it.key to it.value.first() }
                            val reply = PerfQueryHttp.evaluate(parameters, query, "summary", horizon)
                            call.respondText(reply.toString())
                            PerfWorkBudget.release(reply)
                        }
                    }
                }
                tracking.start()
                block(tracking)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.intervals(): List<Interval> {
        // A window of its own for each read: the same one asked twice in a second is answered from the query's cache.
        val until = horizon + asked++
        val window = "from=${horizon - 120_000L}&until=$until"
        val reply = client.get("/api/perf/summary?contract=1&source=history&head=$HEAD&$window").bodyAsText()
        return Json.parseToJsonElement(reply).jsonObject.getValue("configuration").jsonObject
            .getValue("intervals").jsonArray.map { it.jsonObject }
            .map { Interval(checkNotNull(JsonScalars.long(it, "from_ms")), JsonScalars.str(it, "revision")) }
    }

    private fun change(value: Long) {
        assertEquals(emptyMap<String, String>(), config.patch(mapOf("firstByteTimeoutMs" to value)).rejected)
    }

    @Test
    fun `changes queued before one that did not fit keep their own revisions`() = recorded { tracking ->
        repeat(QUEUED + 1) { change(20_000L + it) }
        tracking.drain()

        val read = intervals()
        assertEquals(QUEUED + 1, read.mapNotNull { it.revision }.distinct().size, "the boot's and the eight: $read")
        assertNull(read.last().revision, "what followed the change that did not fit is unknown: $read")

        change(30_000L)
        tracking.drain()
        assertNotNull(intervals().last().revision, "the next recorded change is known again")
    }

    @Test
    fun `a change that did not fit is unknown from where its own gap began`() = recorded { tracking ->
        repeat(QUEUED) { change(20_000L + it) }
        val gapFrom = horizon - 2_000L
        checkNotNull(config.effectiveObserver).changed(
            EffectiveConfigObservation(99L, gapFrom + 1_000L, config.getConfig().asMap(), emptyMap(), gapFrom),
        )
        tracking.drain()

        assertEquals(Interval(gapFrom, null), intervals().last())
    }
}
