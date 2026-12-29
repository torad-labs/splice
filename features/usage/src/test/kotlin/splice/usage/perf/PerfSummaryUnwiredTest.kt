package splice.usage.perf

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.usage.UsageHead
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadWarn
import splice.usage.UsageHeads
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

class PerfSummaryUnwiredTest {
    private fun head(key: String, rows: PerfRowsSource?) = UsageHead(
        key = key,
        label = key,
        usage = HeadUsageSource { UsageView(0, 0, null) },
        warn = UsageHeadWarn(warnPct = 80, warnTokens5h = 0),
        sinks = UsageHeadSinks(perfRows = rows),
    )

    @Test
    fun `a head with no row source says so, and an idle head still reads as an empty window`() = testApplication {
        val heads = listOf(head("unwired", null), head("idle", PerfRowsSource { PerfRowsWindow(emptyList()) }))
        val payloads = PerfPayloads(UsageHeads { heads }) { 100_000_000 }
        application { routing { get("/api/perf/summary") { payloads.summary(call) } } }

        val served = Json.parseToJsonElement(client.get("/api/perf/summary?window=1h").bodyAsText()).jsonObject
            .getValue("heads").jsonArray.map { it.jsonObject }.associateBy { it.getValue("key").jsonPrimitive.content }

        val unwired = served.getValue("unwired")
        assertEquals(
            "the daemon wired no perf row source for this head; /api/perf/summary cannot report its turns",
            unwired.getValue("read_error").jsonPrimitive.content,
        )
        assertEquals(JsonPrimitive(false), unwired["coverage_known"])
        val idle = served.getValue("idle")
        assertNull(idle["read_error"])
        assertEquals(JsonPrimitive(true), idle["coverage_known"])
        assertEquals(JsonPrimitive("no perf rows recorded yet"), idle["note"])
    }
}
