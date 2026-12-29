package splice.usage.perf.query

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.perf.UsageMeasurementStamp
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfLinks
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfScope
import splice.core.perf.observation.PerfStamp
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.history.PerfEvidenceRead
import splice.usage.perf.history.PerfEvidenceSource

/** What the request evidence of one period answers, asked the way the console asks it. */
class PerfEvidenceReductionTest {
    private val identity = PerfIdentity("boot", "build", "version", "config")
    private val scope = PerfScope(
        head = "h",
        model = "m",
        transport = "http",
        local = false,
        compact = false,
        streaming = true,
    )

    @Test
    fun `an open request counts under its newest checkpoint's model when an older one is stored after it`() {
        val events = listOf(
            event("arrival", 10, PerfEventKind.REQUEST_ARRIVED, scope.copy(model = null)),
            event("newest", 20, PerfEventKind.CHECKPOINT, scope.copy(model = "current")),
            event("older", 15, PerfEventKind.CHECKPOINT, scope.copy(model = "replaced")),
        )

        assertEquals("1", arrivals(events, "current"))
        assertEquals("0", arrivals(events, "replaced"))
    }

    @Test
    fun `a request with more events than its example holds still shows how it finished and what it used`() {
        val attempts = (1..3).flatMap { attempt ->
            val links = PerfLinks(requestId = "one", attemptId = "attempt-$attempt")
            listOf(
                event("start-$attempt", attempt * 10L, PerfEventKind.ATTEMPT_STARTED).copy(links = links),
                event("end-$attempt", attempt * 10L + 5, PerfEventKind.ATTEMPT_FINISHED).copy(links = links),
            )
        }
        val events = listOf(event("arrival", 1, PerfEventKind.REQUEST_ARRIVED)) + attempts + listOf(
            event("checkpoint", 40, PerfEventKind.CHECKPOINT),
            event("finish", 50, PerfEventKind.REQUEST_FINISHED),
            event("usage", 51, PerfEventKind.USAGE_RECORDED),
        )

        val timeline = ask("diagnose?$PERIOD", complete(events)).getValue("timeline").jsonObject

        val shown = timeline.getValue("requests").jsonArray.single().jsonObject.getValue("events").jsonArray
        assertEquals(
            listOf(
                "REQUEST_ARRIVED",
                "ATTEMPT_STARTED",
                "ATTEMPT_FINISHED",
                "ATTEMPT_STARTED",
                "ATTEMPT_FINISHED",
                "ATTEMPT_STARTED",
                "REQUEST_FINISHED",
                "USAGE_RECORDED",
            ),
            shown.map { JsonScalars.str(it.jsonObject, "kind") },
        )
        assertEquals("true", JsonScalars.str(timeline, "truncated"))
    }

    @Test
    fun `time observed after the period is not reported as observed inside it`() {
        // The read goes on to 200 for late completions. Nothing was collected until the period ended at 100.
        val gap = listOf(PerfIssue("evidence_coverage_gap", "request_evidence"))
        val read = PerfEvidenceRead(emptyList(), PerfCoverage(0, 200, 100, gap), 200, false)

        val reply = ask("summary?$PERIOD", read)

        assertEquals("100", JsonScalars.str(reply, "requested_duration_ms"))
        assertEquals("0", JsonScalars.str(reply, "observed_duration_ms"))
    }

    @Test
    fun `a request the filter leaves out for its model does not make the compared workload partial`() {
        val other = scope.copy(model = "other", transport = null)
        val events = listOf(
            event("arrival", 10, PerfEventKind.REQUEST_ARRIVED),
            event("finish", 20, PerfEventKind.REQUEST_FINISHED),
            event("usage", 21, PerfEventKind.USAGE_RECORDED).copy(values = measuredUsage),
            event("other-arrival", 30, PerfEventKind.REQUEST_ARRIVED, other).copy(links = PerfLinks(requestId = "two")),
            event("other-finish", 40, PerfEventKind.REQUEST_FINISHED, other).copy(links = PerfLinks(requestId = "two")),
        )

        val comparison = ask("summary?$PERIOD&model=m", complete(events)).getValue("comparison").jsonObject

        val workload = comparison.getValue("workload").jsonObject
        assertEquals("1", JsonScalars.str(workload, "observed_arrivals"))
        assertEquals(JsonArray(emptyList()), workload["reasons"])
        assertEquals("complete", JsonScalars.str(workload, "status"))
        assertEquals("true", JsonScalars.str(workload, "population_complete"))
    }

    private val measuredUsage = mapOf(
        "input_tokens" to 100.0, "output_tokens" to 20.0, "cached_tokens" to 10.0, "missing_usage" to 0.0,
        "usage_cache_write_tokens" to 5.0, "usage_cache_write_1h_tokens" to 0.0, "usage_absorbed_rounds" to 0.0,
        "usage_cut_rounds" to 0.0, "usage_no_request" to 0.0,
    ) + UsageMeasurementStamp.fields.keys.associateWith { 1.0 }

    private fun event(id: String, at: Long, kind: PerfEventKind, scope: PerfScope = this.scope): PerfObservation =
        PerfObservation(
            PerfStamp(id, identity, at, at),
            scope,
            kind,
            links = PerfLinks(requestId = "one"),
            outcome = "ok".takeIf { kind == PerfEventKind.REQUEST_FINISHED },
        )

    private fun complete(events: List<PerfObservation>): PerfEvidenceRead =
        PerfEvidenceRead(events, PerfCoverage(0, 100, 100), 100, true)

    private fun arrivals(events: List<PerfObservation>, model: String): String? =
        JsonScalars.str(
            ask("summary?$PERIOD&model=$model", complete(events)).getValue("counts").jsonObject,
            "known_arrivals",
        )

    private fun ask(path: String, evidence: PerfEvidenceRead): JsonObject {
        val sources = object : PerfQuerySources {
            override fun heads(): Set<String> = setOf("h")
            override fun rows(head: String): PerfRowsSource? = null
            override fun evidence(): PerfEvidenceSource = PerfEvidenceSource { evidence }
        }
        var reply = JsonObject(emptyMap())
        PerfQueryService(sources, clock = WallClock { evidence.asOfMs }).use { service ->
            testApplication {
                application {
                    routing {
                        get("/api/perf/{operation}") {
                            val asked = call.request.queryParameters.entries().associate { it.key to it.value.single() }
                            val operation = call.parameters["operation"].orEmpty()
                            val answer = PerfQueryHttp.evaluate(asked, service, operation, evidence.asOfMs)
                            try { call.respondText(answer.toString()) } finally { PerfWorkBudget.release(answer) }
                        }
                    }
                }
                reply = Json.parseToJsonElement(client.get("/api/perf/$path").bodyAsText()).jsonObject
            }
        }
        return reply
    }
}

private const val PERIOD = "contract=1&source=evidence&from=0&until=100"
