package splice.usage.perf.query

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadWarn
import splice.usage.UsageHeads
import splice.usage.perf.PerfPayloads
import splice.usage.perf.PerfRoutes
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.PerfRowsWindow
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

class PerfLegacySelectorsTest {
    private val head = UsageHead(
        "h",
        "h",
        HeadUsageSource { UsageView(0, 0, null) },
        UsageHeadWarn(80, 0),
        sinks = UsageHeadSinks(perfRows = PerfRowsSource { PerfRowsWindow(emptyList()) }),
    )

    @Test
    fun `legacy roots survive and unsupported selectors are refused`() = testApplication {
        val payloads = PerfPayloads(UsageHeads { listOf(head) }) { 100_000_000 }
        val turns = PerfRoutes(UsageHeadLookup { listOf(head) }, WallClock { 100_000_000 })
        application {
            routing {
                get("/summary") { payloads.summary(call) }
                get("/turns") { turns.turns(call) }
            }
        }
        listOf("/summary", "/turns?head=h").forEach { path ->
            val response = client.get(path)
            assertEquals(HttpStatusCode.OK, response.status)
            val value = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("h", JsonScalars.str(value.getValue("heads").jsonArray.single().jsonObject, "key"))
            assertTrue("contract_version" !in value)
        }
        listOf(
            "/summary?model=m",
            "/summary?session=s",
            "/turns?head=h&transport=mcp",
            "/turns?head=h&streaming=true",
            "/turns?head=h&ask=transport%3Dmcp",
        ).forEach { path ->
            val response = client.get(path)
            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            val value = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("unsupported", JsonScalars.str(value, "status"))
            assertTrue("heads" !in value)
        }
    }

    @Test
    fun `a question beside the request is refused when it sets a selector its answer would not follow`() =
        testApplication {
            val turns = PerfRoutes(UsageHeadLookup { listOf(head) }, WallClock { 100_000_000 })
            application { routing { get("/turns") { turns.turns(call) } } }
            val reasons = listOf(
                "n%3D1%26n%3D2",
                "head%3Dother",
                "since%3D0",
                "time_zone%3DAsia%2FTokyo",
            ).map { ask ->
                val response = client.get("/turns?head=h&ask=n%3D1&ask=$ask")
                assertEquals(HttpStatusCode.UnprocessableEntity, response.status, ask)
                val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error")
                JsonScalars.str(error.jsonObject, "reason")
            }
            assertEquals(
                listOf("duplicate_parameter") + List(3) { "ask_shares_head_since_and_time_zone_of_the_request" },
                reasons,
            )

            val both = client.get("/turns?head=h&since=0&time_zone=UTC&ask=n%3D1&ask=n%3D1%26order%3Dprice")
            assertEquals(HttpStatusCode.OK, both.status)
        }
}
