package splice.usage.perf

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.WallClock
import splice.usage.USAGE_READ_PENDING_HEADER
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadWarn
import splice.usage.UsageReadPreparation
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

class PerfPendingProjectTest {
    private val head = UsageHead(
        key = "kimi",
        label = "claude-kimi",
        usage = HeadUsageSource { UsageView(0, 0, null) },
        warn = UsageHeadWarn(warnPct = 80, warnTokens5h = 0),
        sinks = UsageHeadSinks(perfRows = PerfRowsSource { PerfRowsWindow(emptyList()) }),
    )
    private val stillPreparing = object : UsageReadPreparation {
        override fun economicsReady(head: UsageHead): Boolean = true

        override fun requestsReady(head: UsageHead, sinceMs: Long): Boolean = false
    }

    @Test
    fun `a pending reply to a project filter answers without reading the session registry`() = testApplication {
        val routes = PerfRoutes(
            UsageHeadLookup { listOf(head) },
            WallClock { 20_000 },
            preparation = stillPreparing,
            projects = RequestProjects { error("a reply that reads no row asked the session registry") },
        )
        application { routing { get("/api/perf/turns") { routes.turns(call) } } }

        val response = client.get("/api/perf/turns?head=kimi&since=0&project=%2Fp%2Facme&ask=project%3D%2Fp%2Fother") {
            header(USAGE_READ_PENDING_HEADER, "1")
        }

        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val served = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("heads").jsonArray.single()
        assertTrue(served.jsonObject.getValue("read_pending").jsonPrimitive.boolean)
    }
}
