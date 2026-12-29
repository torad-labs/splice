package splice.usage.sources.observability

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.perf.observation.PerfHistory
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.history.PerfEvidenceSource
import splice.usage.perf.query.PerfQueryHttp
import splice.usage.perf.query.PerfQueryService
import splice.usage.perf.query.PerfQuerySources

/** The performance queries as the daemon serves them: `/api/perf/<operation>`, and `/api/perf/turns` for rows. */
internal class PerfQueryRoute(private val sources: PerfQuerySources, private val nowMs: Long) {
    fun ask(url: String): JsonObject {
        var body = ""
        PerfQueryService(sources, clock = WallClock { nowMs }).use { service ->
            testApplication {
                application {
                    routing {
                        get("/api/perf/{operation}") {
                            val asked = checkNotNull(call.parameters["operation"])
                            val operation = if (asked == "turns") "rows" else asked
                            val selected = call.request.queryParameters.entries()
                            val parameters = selected.associate { it.key to it.value.first() }
                            val reply = PerfQueryHttp.evaluate(parameters, service, operation, nowMs)
                            try {
                                call.respondText(reply.toString())
                            } finally {
                                PerfWorkBudget.release(reply)
                            }
                        }
                    }
                }
                body = client.get(url).bodyAsText()
            }
        }
        return Json.parseToJsonElement(body).jsonObject
    }

    /** The codes of every problem a reply reports about its own coverage. */
    fun issues(reply: JsonObject): List<String?> {
        val issues = reply.getValue("coverage").jsonObject.getValue("issues").jsonArray
        return issues.map { JsonScalars.str(it.jsonObject, "code") }
    }
}

/** One command, `test`, with only the stores a test gives it. */
internal class PerfStores(
    private val history: PerfHistory? = null,
    private val evidence: PerfEvidenceSource? = null,
    private val rows: PerfRowsSource? = null,
) : PerfQuerySources {
    override fun heads(): Set<String> = setOf("test")
    override fun rows(head: String): PerfRowsSource? = rows
    override fun history(): PerfHistory? = history
    override fun evidence(): PerfEvidenceSource? = evidence
}
