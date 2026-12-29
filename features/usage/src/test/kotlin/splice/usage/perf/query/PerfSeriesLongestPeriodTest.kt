package splice.usage.perf.query

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.future.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfScope
import splice.core.util.WallClock
import splice.usage.perf.PerfRowsSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class PerfSeriesLongestPeriodTest {
    // 3,000 models of about 220 characters an entry pass the reply's 523,776 characters at any interval width.
    private val live = PerfAggregateSnapshot(
        PerfIdentity("boot", "build", "1", "config"),
        0,
        60_000,
        (0 until 3_000).map { model ->
            val scope = PerfScope(head = "h", model = "model-$model")
            PerfAggregatePoint("requests_finished", scope, 0, 60_000, 1, 1.0, 1.0, 1.0)
        },
        PerfCoverage(0, 60_000, 60_000),
    )
    private val sources = object : PerfQuerySources {
        override fun heads(): Set<String> = setOf("h")
        override fun rows(head: String): PerfRowsSource? = null
        override fun live(): PerfAggregateSnapshot = live
    }

    @Test
    fun `the longest period a series can ask for is answered when no width makes it fit`() = testApplication {
        val service = PerfQueryService(sources, clock = WallClock { 60_000 })
        application {
            routing {
                get("/api/perf/series") {
                    val asked = call.request.queryParameters.entries().associate { it.key to it.value.single() }
                    // On a daemon thread, and closed there: a series that never ends keeps the service's lock, and
                    // closing it from here would wait for that lock instead of failing at the deadline.
                    val reply = CompletableFuture.supplyAsync {
                        service.use { PerfQueryHttp.evaluate(asked, it, "series", 60_000).toString() }
                    }
                    call.respondText(reply.completeOnTimeout(NO_REPLY, DEADLINE_S, TimeUnit.SECONDS).await())
                }
            }
        }

        val reply = client.get("/api/perf/series?contract=1&source=live&from=0&until=${Long.MAX_VALUE}").bodyAsText()

        assertEquals(
            """{"schema_version":1,"contract_version":1,"status":"partial",""" +
                """"error":{"code":"result_limit","reason":"query_result_exceeds_budget"}}""",
            reply,
        )
    }
}

private const val NO_REPLY = "no reply within the deadline"

// The reply takes about fifty renderings of the series, a second or two; the test engine gives a test sixty seconds.
private const val DEADLINE_S = 40L
